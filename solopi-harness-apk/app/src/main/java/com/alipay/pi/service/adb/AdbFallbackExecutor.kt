package com.alipay.pi.service.adb

import android.content.Context
import android.util.DisplayMetrics
import android.util.Log
import com.alipay.pi.service.accessibility.PhoneActionSupport
import com.alipay.pi.service.accessibility.UiLocator
import com.alipay.pi.testing.LocalGestureReplay
import com.alipay.pi.testing.LocalBatchGestureReplay
import com.alipay.pi.testing.RecordedMultiTouchCollector
import com.alipay.pi.testing.FocusedInputSnapshot
import com.alipay.pi.testing.LegacyAdbTextPolicy
import com.google.gson.JsonObject
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay

/**
 * Executes phone automation commands via ADB shell when the accessibility
 * service is unavailable. Uses [AdbManager] to send shell commands over
 * the ADB protocol (kadb), which works on production user builds without
 * requiring root or shell permissions — only WiFi ADB connection.
 *
 * Compared to the old ShellExecutor (which used Runtime.exec and required
 * shell/root), this executor sends commands through the ADB protocol to
 * the target device, making it work on any connected device.
 */
class AdbFallbackExecutor(
    private val adbManager: AdbManager,
    private val context: Context
) {
    companion object {
        private const val TAG = "AdbFallbackExecutor"
        private const val MAX_SCREENSHOT_BYTES = 16 * 1024 * 1024
        private const val CLIPBOARD_ACTION = "com.alipay.pi.SET_CLIPBOARD"
        private const val UI_DUMP_COMMAND = "umask 077; f=\$(mktemp /data/local/tmp/pi-ui-XXXXXX) || exit 1; " +
            "trap 'rm \"\$f\"' EXIT; uiautomator dump \"\$f\" >/dev/null 2>&1 && cat \"\$f\""
        private val UI_DUMP_COMPRESSED_COMMAND = UI_DUMP_COMMAND.replace("uiautomator dump ", "uiautomator dump --compressed ")
    }

    /** Whether ADB is connected and available for fallback operations. */
    val isAvailable: Boolean
        get() = adbManager.isConnected

    val isLocalAvailable: Boolean
        get() = adbManager.isLocalConnected

    suspend fun executeLocalShellCommand(command: String): AdbResult? =
        adbManager.withStableConnection(localOnly = true) { adbManager.executeShell(command) }

    internal suspend fun <T> withStableLocalConnection(work: suspend () -> T): T? =
        adbManager.withStableConnection(localOnly = true, work = work)

    /** Guarded fallback when Android hides a system permission window from accessibility. */
    internal suspend fun clickSystemPermissionButton(resourceId: String, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        return adbManager.withStableConnection(localOnly = true) {
            suspend fun selected(): Pair<String, UiLocator.Rect>? {
                val xml = (adbManager.executeShell(UI_DUMP_COMMAND) as? AdbResult.Success)?.output ?: return null
                val root = UiLocator.parseXml(xml) ?: return null
                return SystemPermissionTarget.find(root, resourceId, width, height)
            }
            val first = selected() ?: return@withStableConnection false
            if (selected() != first) return@withStableConnection false
            adbManager.executeShell("input tap ${first.second.centerX} ${first.second.centerY}") is AdbResult.Success
        } ?: false
    }

    internal enum class LegacyTextResult { VERIFIED, UNAVAILABLE, TARGET_MISSING, UNSUPPORTED_TEXT, NOT_CONFIRMED }

    /** Submit once through a temporary IME after rechecking the focused field. */
    internal suspend fun submitLegacyEditorAction(expectedText: String, validateTarget: suspend (String) -> Boolean = { true },
        focusedSnapshot: (suspend () -> FocusedInputSnapshot?)? = null): LegacyTextResult {
        if (!LegacyAdbTextPolicy.supportsUnicode(expectedText)) return LegacyTextResult.UNSUPPORTED_TEXT
        return adbManager.withStableConnection(localOnly = true) {
            suspend fun snapshot(): FocusedInputSnapshot? = if (focusedSnapshot != null) focusedSnapshot() else
                (adbManager.executeShell(UI_DUMP_COMMAND) as? AdbResult.Success)?.output?.let(FocusedInputSnapshot::parse)
            val before = snapshot()?.takeIf { it.text == expectedText } ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
            if (!validateTarget(before.packageName)) return@withStableConnection LegacyTextResult.UNAVAILABLE
            val previous = LegacyImeRecovery.begin(context) ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
            val lease = try { LegacyImeLease.open(adbManager, context.packageName, previous) }
                catch (error: CancellationException) { LegacyImeRecovery.finish(context, false); throw error }
                catch (_: Exception) { LegacyImeRecovery.finish(context, false); return@withStableConnection LegacyTextResult.UNAVAILABLE }
            var result = LegacyTextResult.UNAVAILABLE
            try {
                if (lease.start()) {
                    val ready = withTimeoutOrNull(5_000L) {
                        while (!LegacyReplayInputMethod.ready(before.packageName, expectedText)) delay(100)
                        true
                    } == true
                    val focused = if (ready) snapshot() else null
                    val selected = (adbManager.executeShell("settings get secure default_input_method") as? AdbResult.Success)?.output?.trim()
                    if (focused != null && before.sameTarget(focused) && focused.text == expectedText && validateTarget(before.packageName) &&
                        selected == "${context.packageName}/.service.adb.LegacyReplayInputMethod") {
                        result = if (LegacyReplayInputMethod.submit(before.packageName, expectedText)) LegacyTextResult.VERIFIED
                            else LegacyTextResult.NOT_CONFIRMED
                    }
                }
            } finally {
                val restored = withContext(NonCancellable) { try { lease.finish() } finally { lease.close() } }
                LegacyImeRecovery.finish(context, restored)
                if (!restored) result = LegacyTextResult.NOT_CONFIRMED
            }
            result
        } ?: LegacyTextResult.UNAVAILABLE
    }

    /** Run only on a stable local transport and confirm the focused non-password field. */
    internal suspend fun replaceLegacyFocusedText(text: String, target: UiLocator.NodeQuery? = null): LegacyTextResult {
        val keyEventsAvailable = text.isEmpty() || runCatching {
            android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
                .getEvents(text.toCharArray()) != null
        }.getOrDefault(false)
        if (!LegacyAdbTextPolicy.supportsUnicode(text)) {
            return LegacyTextResult.UNSUPPORTED_TEXT
        }
        val useIme = !LegacyAdbTextPolicy.supports(text) || !keyEventsAvailable
        return adbManager.withStableConnection(localOnly = true) {
            val dumpCommand = if (target?.extraFields?.containsKey("xpath") == true) UI_DUMP_COMPRESSED_COMMAND else UI_DUMP_COMMAND
            suspend fun dump(): String? = (adbManager.executeShell(dumpCommand) as? AdbResult.Success)?.output
            suspend fun snapshot(): FocusedInputSnapshot? =
                dump()?.let(FocusedInputSnapshot::parse)
            suspend fun command(value: String): Boolean = adbManager.executeShell(value) is AdbResult.Success
            val selected = if (target != null) {
                val raw = dump() ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
                val root = UiLocator.parseXml(raw) ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
                val matches = UiLocator.bestLegacyMatches(root, target)
                if (matches.isEmpty()) return@withStableConnection LegacyTextResult.TARGET_MISSING
                val node = matches.singleOrNull() ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
                val expected = FocusedInputSnapshot.fromNode(node) ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
                val bounds = node.bounds ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
                val screen = target.currentScreenSize ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
                if (bounds.right > screen.first || bounds.bottom > screen.second) return@withStableConnection LegacyTextResult.UNAVAILABLE
                // Code security: only validated in-screen integer coordinates enter the shell command.
                if (!command("input tap ${bounds.centerX} ${bounds.centerY}")) return@withStableConnection LegacyTextResult.NOT_CONFIRMED
                expected to (FocusedInputSnapshot.countStableIdentity(root, expected) == 1)
            } else null
            val initialDump = dump() ?: return@withStableConnection if (selected == null) LegacyTextResult.UNAVAILABLE else LegacyTextResult.NOT_CONFIRMED
            val before = FocusedInputSnapshot.parse(initialDump)
                ?: return@withStableConnection if (selected == null) LegacyTextResult.UNAVAILABLE else LegacyTextResult.NOT_CONFIRMED
            // Code security: do not clear a field whose content changed after target selection.
            if (selected != null && selected.first.text != before.text) return@withStableConnection LegacyTextResult.NOT_CONFIRMED
            if (selected != null && !selected.first.sameTarget(before)) {
                val root = UiLocator.parseXml(initialDump) ?: return@withStableConnection LegacyTextResult.NOT_CONFIRMED
                val resolved = target?.let { UiLocator.bestLegacyMatches(root, it).singleOrNull() }
                    ?.let(FocusedInputSnapshot::fromNode)
                // Code security: allow moved bounds only when both snapshots uniquely identify the same focused field.
                if (!selected.second || !selected.first.sameStableIdentity(before) || resolved == null ||
                    !resolved.sameTarget(before) || resolved.text != before.text ||
                    FocusedInputSnapshot.countStableIdentity(root, before) != 1) return@withStableConnection LegacyTextResult.NOT_CONFIRMED
            }
            if (useIme) {
                val previousIme = LegacyImeRecovery.begin(context) ?: return@withStableConnection LegacyTextResult.UNAVAILABLE
                val lease = try { LegacyImeLease.open(adbManager, context.packageName, previousIme) }
                    catch (error: CancellationException) { LegacyImeRecovery.finish(context, false); throw error }
                    catch (_: Exception) {
                        LegacyImeRecovery.finish(context, false)
                        return@withStableConnection LegacyTextResult.UNAVAILABLE
                    }
                var result = LegacyTextResult.NOT_CONFIRMED
                var started = false
                try {
                    started = lease.start()
                    if (started) {
                        val ready = withTimeoutOrNull(5_000L) {
                            while (!LegacyReplayInputMethod.ready(before.packageName, before.text)) delay(100)
                            true
                        } == true
                        val focused = if (ready) snapshot() else null
                        val selectedIme = (adbManager.executeShell("settings get secure default_input_method") as? AdbResult.Success)?.output?.trim()
                        val expectedIme = "${context.packageName}/.service.adb.LegacyReplayInputMethod"
                        if (focused != null && before.sameTarget(focused) && before.text == focused.text && selectedIme == expectedIme &&
                            LegacyReplayInputMethod.replace(before.packageName, before.text, text)) {
                            val verified = withTimeoutOrNull(4_000L) {
                                while (true) {
                                    val after = snapshot()
                                    if (after != null && before.sameTarget(after) && after.text == text) return@withTimeoutOrNull true
                                    delay(100)
                                }
                                @Suppress("UNREACHABLE_CODE") false
                            } == true
                            if (verified) result = LegacyTextResult.VERIFIED
                        }
                    }
                } finally {
                    val restored = withContext(NonCancellable) {
                        try { lease.finish() } finally { lease.close() }
                    }
                    LegacyImeRecovery.finish(context, restored)
                    if (!restored) result = LegacyTextResult.NOT_CONFIRMED
                }
                return@withStableConnection result
            }
            if (!command("input keyevent 123")) return@withStableConnection LegacyTextResult.NOT_CONFIRMED
            if (before.text.isNotEmpty()) {
                val keys = List(before.text.length + 1) { "67" }.joinToString(" ")
                if (!command("input keyevent $keys")) return@withStableConnection LegacyTextResult.NOT_CONFIRMED
            }
            val cleared = snapshot()
            if (cleared == null || !before.sameTarget(cleared) || cleared.text.isNotEmpty()) {
                return@withStableConnection LegacyTextResult.NOT_CONFIRMED
            }
            if (text.isNotEmpty()) {
                for (segment in LegacyAdbTextPolicy.segments(text)) {
                    val encoded = segment.replace(" ", "%s")
                    val quoted = "'" + encoded.replace("'", "'\\''") + "'"
                    if (!command("input text $quoted")) return@withStableConnection LegacyTextResult.NOT_CONFIRMED
                }
            }
            val after = snapshot()
            if (after != null && before.sameTarget(after) && after.text == text) LegacyTextResult.VERIFIED
            else LegacyTextResult.NOT_CONFIRMED
        } ?: LegacyTextResult.UNAVAILABLE
    }

    // ========================================================================
    // ADB Connection Management (delegated to AdbManager)
    // ========================================================================

    suspend fun connect(host: String, port: Int = 5555): String {
        val stateBefore = adbManager.connectionState.value
        adbManager.connect(host, port)
        // Wait briefly for state to settle
        kotlinx.coroutines.delay(500)
        val stateAfter = adbManager.connectionState.value
        return when (stateAfter) {
            is AdbConnectionState.Connected -> resultJson(true, "Connected to $host:$port")
            is AdbConnectionState.Connecting -> resultJson(true, "Connecting to $host:$port... (check status with phone_adb_status)")
            is AdbConnectionState.Error -> resultJson(false, "Connection to $host:$port failed: ${stateAfter.message}")
            is AdbConnectionState.Disconnected -> resultJson(false, "Connection to $host:$port failed: still disconnected")
        }
    }

    suspend fun disconnect(): String {
        adbManager.disconnect()
        return resultJson(true, "Disconnected from ADB device")
    }

    fun getStatus(): String {
        val state = adbManager.connectionState.value
        val json = JsonObject()
        json.addProperty("connected", adbManager.isConnected)
        json.addProperty("state", when (state) {
            is AdbConnectionState.Disconnected -> "disconnected"
            is AdbConnectionState.Connecting -> "connecting"
            is AdbConnectionState.Connected -> "connected"
            is AdbConnectionState.Error -> "error: ${state.message}"
        })
        json.addProperty("message", when (state) {
            is AdbConnectionState.Disconnected -> "No ADB device connected"
            is AdbConnectionState.Connecting -> "Connecting..."
            is AdbConnectionState.Connected -> "ADB device connected"
            is AdbConnectionState.Error -> "Connection error: ${state.message}"
        })
        return json.toString()
    }

    suspend fun pair(host: String, port: Int, code: String): String {
        val address = "$host:$port"
        return when (val result = adbManager.pair(address, code)) {
            is AdbResult.Success -> resultJson(true, "Paired with $address — ${result.output}")
            is AdbResult.Error -> resultJson(false, "Pairing with $address failed: ${result.message}")
        }
    }

    // ========================================================================
    // Gesture & Automation Commands
    // ========================================================================

    suspend fun click(x: Int, y: Int): String {
        return executeShell("input tap $x $y", "click ($x, $y)")
    }

    internal suspend fun multiClick(x: Int, y: Int, count: Int, intervalMs: Long): LocalGestureReplay.Result =
        LocalBatchGestureReplay(context, adbManager).executeTaps(x, y, count, intervalMs)

    internal suspend fun recordedMultiTouch(samples: List<RecordedMultiTouchCollector.Sample>): LocalGestureReplay.Result =
        LocalBatchGestureReplay(context, adbManager).executeMulti(samples)

    suspend fun longClick(x: Int, y: Int, durationMs: Long = 500): String {
        return executeShell("input swipe $x $y $x $y $durationMs", "long click ($x, $y)")
    }

    suspend fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long = 300): String {
        return executeShell("input swipe $startX $startY $endX $endY $durationMs", "swipe ($startX,$startY)->($endX,$endY)")
    }

    internal suspend fun continuousGesture(points: List<PhoneActionSupport.ScreenPoint>, durationMs: Long, equalSegmentTime: Boolean = false,
                                           offsetsMs: List<Long>? = null): LocalGestureReplay.Result =
        if (equalSegmentTime && points.size > 2 && offsetsMs == null)
            LocalBatchGestureReplay(context, adbManager).execute(points, durationMs)
        else LocalGestureReplay(context, adbManager).execute(points, durationMs, equalSegmentTime, offsetsMs)

    suspend fun scroll(direction: String, startX: Int, startY: Int, endX: Int, endY: Int): String {
        return executeShell("input swipe $startX $startY $endX $endY 500", "scroll $direction")
    }

    /**
     * Convenience overload: scroll in a direction using screen metrics
     * to calculate swipe coordinates.
     */
    suspend fun scroll(direction: String): String {
        val metrics = getScreenMetrics()
            ?: return resultJson(false, "Cannot get screen metrics for scroll")
        val points = PhoneActionSupport.scrollPoints(metrics.widthPixels, metrics.heightPixels, direction, 40)
            ?: return resultJson(false, "Invalid direction or display dimensions")
        val (startX, startY) = points[0]
        val (endX, endY) = points[1]
        return executeShell("input swipe $startX $startY $endX $endY 500", "scroll $direction")
    }

    suspend fun pressBack(): String {
        return executeShell("input keyevent 4", "press back")
    }

    suspend fun pressHome(): String {
        return executeShell("input keyevent 3", "press home")
    }

    suspend fun pressRecents(): String {
        return executeShell("input keyevent 187", "press recents")
    }

    suspend fun inputText(text: String): String {
        val escaped = text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("'", "\\'")
            .replace("$", "\\$")
            .replace("`", "\\`")

        val broadcastResult = adbManager.executeShell(
            "am broadcast -a $CLIPBOARD_ACTION --es text \"$escaped\""
        )
        if (broadcastResult is AdbResult.Error) {
            Log.w(TAG, "Clipboard broadcast failed: ${broadcastResult.message}, trying input text")
            val inputEscaped = text
                .replace(" ", "%s")
                .replace("&", "\\&")
                .replace("<", "\\<")
                .replace(">", "\\>")
                .replace("(", "\\(")
                .replace(")", "\\)")
                .replace("|", "\\|")
                .replace(";", "\\;")
                .replace("\"", "\\\"")
                .replace("'", "\\'")
                .replace("$", "\\$")
            return executeShell("input text $inputEscaped", "input text")
        }
        return executeShell("input keyevent 279", "input text (paste)")
    }

    suspend fun openApp(packageName: String): String {
        // Try monkey first as it auto-resolves the launch activity
        val result = executeShell(
            "monkey -p $packageName -c android.intent.category.LAUNCHER 1",
            "open app $packageName"
        )
        if (result.contains("\"success\":false")) {
            val launchResult = executeShell(
                "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $packageName",
                "open app $packageName (am start)"
            )
            if (launchResult.contains("\"success\":false")) {
                val dumpResult = adbManager.executeShell("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $packageName 2>/dev/null | tail -1")
                val component = (dumpResult as? AdbResult.Success)?.output?.trim()
                if (!component.isNullOrBlank() && component.contains("/")) {
                    return executeShell(
                        "am start -n $component",
                        "open app $packageName (am start -n)"
                    )
                }
            }
            return launchResult
        }
        return result
    }

    suspend fun getUiTree(compressed: Boolean = false): String {
        val result = adbManager.executeShell(if (compressed) UI_DUMP_COMPRESSED_COMMAND else UI_DUMP_COMMAND)
        return when (result) {
            is AdbResult.Success -> {
                val xml = result.output.trim()
                if (xml.startsWith("<")) {
                    resultJson(true, xml)
                } else {
                    resultJson(false, "ADB UI dump returned non-XML output")
                }
            }
            is AdbResult.Error -> resultJson(false, "ADB UI dump failed: ${result.message}")
        }
    }

    /** Capture into unique private temporary files and return the PNG bytes. */
    suspend fun takeScreenshot(localOnly: Boolean = false): ByteArray? =
        adbManager.withStableConnection(localOnly) { takeScreenshotOnStableConnection() }

    private suspend fun takeScreenshotOnStableConnection(): ByteArray? {
        val remotePath = "/data/local/tmp/pi-shot-${UUID.randomUUID()}.png"
        val localFile = try { File.createTempFile("pi-screenshot-", ".png", context.cacheDir) }
            catch (_: Exception) { return null }
        var remoteOwned = false

        try {
            // The generated name contains only UUID characters. Noclobber and umask
            // avoid sharing another capture's file or exposing it to other users.
            // Code security: a failed exclusive create never authorizes deletion of the existing file.
            val capResult = adbManager.executeShell("umask 077; (set -C; : > '$remotePath') || exit 1; screencap -p '$remotePath' || { rm -f '$remotePath'; exit 1; }")
            if (capResult is AdbResult.Error) {
                Log.e(TAG, "ADB screencap command failed: ${capResult.message}")
                return null
            }
            remoteOwned = true

            // Step 2: pull the file from device to local
            val pullResult = adbManager.pullFile(remotePath, localFile.absolutePath)
            if (pullResult is AdbResult.Error) {
                Log.e(TAG, "ADB pull screenshot failed: ${pullResult.message}")
                return null
            }

            if (!localFile.exists() || localFile.length() !in 1L..MAX_SCREENSHOT_BYTES.toLong()) {
                Log.e(TAG, "Screenshot file not created or empty: ${localFile.absolutePath}")
                return null
            }

            // Code security: enforce the limit on the read itself as well as the file metadata.
            val bytes = localFile.inputStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > MAX_SCREENSHOT_BYTES - output.size()) return null
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            Log.d(TAG, "ADB screenshot captured: ${bytes.size / 1024}KB")
            return bytes
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "ADB screenshot failed", e)
            return null
        } finally {
            localFile.delete()
            if (remoteOwned) withContext(NonCancellable) {
                withTimeoutOrNull(5_000) { adbManager.executeShell("rm '$remotePath'") }
            }
        }
    }

    suspend fun executeShellCommand(command: String): AdbResult {
        return adbManager.executeShell(command)
    }

    fun getScreenMetrics(): DisplayMetrics? {
        return try {
            val metrics = DisplayMetrics()
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getMetrics(metrics)
            metrics
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get screen metrics", e)
            null
        }
    }

    private suspend fun executeShell(command: String, actionName: String): String {
        return when (val result = adbManager.executeShell(command)) {
            is AdbResult.Success -> resultJson(true, "$actionName via ADB")
            is AdbResult.Error -> resultJson(false, "$actionName via ADB failed: ${result.message}")
        }
    }

    private fun resultJson(success: Boolean, message: String): String {
        val json = JsonObject()
        json.addProperty("success", success)
        json.addProperty("message", message)
        json.addProperty("method", "adb")
        return json.toString()
    }
}
