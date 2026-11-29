package com.alipay.pi.service.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Diagnostic only: never enters, sends, clears, or logs message content. */
@RunWith(AndroidJUnit4::class)
class SecondaryWechatInputDiagnosticInstrumentedTest {
    @Test fun reportWechatInputConnection() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        // Supplying a contact explicitly opts in to this read-only diagnostic.
        assumeTrue("Contact argument required", args.getString("wechatContact") != null)
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        require(instrumentation.context.packageName == "${context.packageName}.test")
        require(context.packageManager.checkSignatures(context.packageName, instrumentation.context.packageName) == PackageManager.SIGNATURE_MATCH)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val contact = requireNotNull(args.getString("wechatContact")).also {
            require(it.isNotBlank() && it.length <= 200 && it.none(Char::isISOControl)) { "Invalid contact parameter" }
        }
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) delay(100)
        val service = AccessibilityCoreService.instance ?: error("Accessibility service is not connected")
        val oldFlag = service.serviceInfo.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0
        val adb = AdbManager(context)
        var changed = false
        try {
            instrumentation.runOnMainSync {
                val info = requireNotNull(service.serviceInfo)
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                service.serviceInfo = info
                changed = true
            }
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toIntOrNull() ?: AdbManager.DEFAULT_PORT)
            check(adb.connectionState.value is AdbConnectionState.Connected) { "Paired internal ADB is unavailable" }
            val session = SecondaryDisplayManager(context, adb).start(SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS).getOrThrow()
            try {
                val launcher = context.packageManager.getLaunchIntentForPackage(WECHAT)
                    ?: error("WeChat launcher unavailable")
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(launcher.component)
                check(session.startActivity(intent) == 0) { "WeChat could not be opened on secondary display" }
                val ocr = LocalScreenOcr()
                var screen = stableScreen(service, session.displayId, ocr, "WAIT_INITIAL_WECHAT_SCREEN", contact)
                    ?: stop("SCREEN_UNAVAILABLE")
                if (!isTitle(screen, contact)) {
                    val candidates = unique(screen.lines.filter {
                        normalized(it.text) == normalized(contact) && it.bounds.top >= screen.height / 8 &&
                            it.bounds.bottom < screen.height * 9 / 10
                    })
                    if (candidates.size != 1) stop("CONTACT_NOT_UNIQUE")
                    if (!tap(service, session.displayId, screen.windowId, candidates.single().centerX(), candidates.single().centerY())) {
                        stop("CONTACT_TOUCH_FAILED")
                    }
                    delay(700)
                    screen = stableScreen(service, session.displayId, ocr, "WAIT_CONTACT_CHAT_SCREEN", contact)
                        ?: stop("CHAT_SCREEN_UNAVAILABLE")
                }
                if (!isTitle(screen, contact)) stop("CHAT_TITLE_NOT_UNIQUE")
                // Empty custom-drawn fields have no reliable OCR target. Only explicit, unique visible
                // input placeholders are accepted; never guess from a blank rectangle.
                val hints = unique(screen.lines.filter {
                    normalized(it.text).removePrefix("|").trim() in INPUT_HINTS && it.bounds.top >= screen.height * 2 / 3 &&
                        it.bounds.bottom <= screen.height
                })
                if (hints.size != 1 || screen.lines.any { normalized(it.text).contains("按住说话") }) {
                    stop("INPUT_TARGET_NOT_UNIQUE")
                }
                val point = hints.single()
                if (!tap(service, session.displayId, screen.windowId, point.centerX(), point.centerY())) stop("INPUT_TOUCH_FAILED")
                delay(500)
                val appWindows = service.windowsOnAllDisplays[session.displayId].orEmpty()
                    .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                val app = appWindows.singleOrNull()
                val root = app?.root
                val appMatches = try { root?.packageName?.toString() == WECHAT && root.windowId == app?.id }
                    finally { root?.recycle() }
                val input = service.inputMethod
                val editor = input?.currentInputEditorInfo
                val connection = input?.currentInputConnection
                val epoch = service.inputSessionEpoch.get()
                val surrounding = if (editor?.packageName == WECHAT && connection != null) {
                    runCatching { connection.getSurroundingText(2_001, 2_001, 0) }.getOrNull()
                } else null
                val sessionCurrent = if (app != null && input != null && editor != null) withContext(Dispatchers.Main.immediate) {
                    isConfirmedConnectionCurrent(service, input, editor,
                        ConfirmedSecondaryInputTarget(session.displayId, app.id, WECHAT, epoch))
                } else false
                val active = service.rootInActiveWindow
                val activeMatches = try { active?.windowId == app?.id && active?.packageName?.toString() == WECHAT }
                    finally { active?.recycle() }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("wechat_input_diagnostic", "OBSERVED")
                    putBoolean("application_matches", appMatches)
                    putBoolean("window_focused", app?.isFocused == true)
                    putBoolean("active_window_matches", activeMatches)
                    putBoolean("input_started", input?.currentInputStarted == true)
                    putBoolean("editor_matches", editor?.packageName == WECHAT)
                    putBoolean("input_epoch_unchanged", epoch == service.inputSessionEpoch.get())
                    putBoolean("session_current", sessionCurrent)
                    putBoolean("input_type_allowed", editor?.let { isAllowedInputType(it.inputType) } == true)
                    putBoolean("connection_available", connection != null)
                    putBoolean("readback_available", surrounding != null)
                    putBoolean("draft_empty", surrounding?.text?.isEmpty() == true)
                    putBoolean("offset_zero", surrounding?.offset == 0)
                    if (surrounding != null) putInt("readback_offset", surrounding.offset)
                    putBoolean("selection_start_zero", surrounding?.selectionStart == 0)
                    putBoolean("selection_end_zero", surrounding?.selectionEnd == 0)
                })
            } finally {
                session.release()
                report("DISPLAY_RELEASED")
            }
        } finally {
            adb.disconnect()
            if (changed) instrumentation.runOnMainSync {
                service.serviceInfo?.let { info ->
                    info.flags = if (oldFlag) info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                        else info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR.inv()
                    service.serviceInfo = info
                }
            }
            check(automation != null)
        }
    }

    internal data class Screen(val width: Int, val height: Int, val windowId: Int, val lines: List<OcrLine>)

    internal suspend fun stableScreen(service: AccessibilityCoreService, displayId: Int, ocr: LocalScreenOcr,
                                      waitStage: String, contact: String): Screen? {
        var lastScreenshotRequestAt = 0L
        suspend fun capture(): Screen? {
            val window = service.windowsOnAllDisplays[displayId].orEmpty()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
            if (window == null) { report("WINDOW_UNAVAILABLE"); return null }
            val root = window.root
            if (root == null) { report("ROOT_UNAVAILABLE"); return null }
            val matches = try { root.packageName?.toString() == WECHAT && root.windowId == window.id }
                finally { root.recycle() }
            if (!matches) { report("ROOT_MISMATCH"); return null }
            val wait = 1_000L - (SystemClock.uptimeMillis() - lastScreenshotRequestAt)
            if (lastScreenshotRequestAt != 0L && wait > 0L) delay(wait)
            lastScreenshotRequestAt = SystemClock.uptimeMillis()
            val shot = service.takeTimedScreenshot(displayId)
            if (shot == null) { report("SCREENSHOT_UNAVAILABLE"); return null }
            return try {
                val result = ocr.recognize(shot.bitmap)
                if (result.status != OcrStatus.COMPLETE || result.lines.isEmpty()) {
                    report("OCR_UNAVAILABLE"); null
                } else Screen(shot.bitmap.width, shot.bitmap.height, window.id, result.lines)
            } finally { shot.bitmap.recycle() }
        }
        report(waitStage)
        return withTimeoutOrNull(20_000L) {
            while (true) {
                val first = capture()
                if (first != null) {
                    delay(400)
                    val second = capture()
                    if (second != null && first.width == second.width && first.height == second.height &&
                        first.windowId == second.windowId) {
                        // Compare only the text used for a decision; unrelated clock and chat text can change.
                        if (sameDecisionLines(first, second, contact)) return@withTimeoutOrNull second
                    }
                    if (second != null) report("FRAME_DIFFERENT")
                }
                delay(350)
            }
            @Suppress("UNREACHABLE_CODE") null
        }
    }

    private fun sameDecisionLines(first: Screen, second: Screen, contact: String): Boolean {
        fun canonical(value: String) = normalized(value).replace("|", "").replace("│", "").trim()
        fun titleLines(screen: Screen) = screen.lines.filter {
            normalized(it.text) == normalized(contact) && it.bounds.top >= 0 && it.bounds.bottom <= screen.height / 5
        }
        val titleFirst = unique(titleLines(first))
        val titleSecond = unique(titleLines(second))
        val hasTitle = titleFirst.isNotEmpty() || titleSecond.isNotEmpty()
        // The chat title must be an exact, unique contact match in each frame. Detection is
        // engine-independent: either recognizer can supply it, and duplicate overlapping boxes
        // from both recognizers still represent one title.
        if (hasTitle && (titleFirst.size != 1 || titleSecond.size != 1)) return false
        fun detections(screen: Screen): Map<String, List<Rect>> {
            val grouped = mutableMapOf<String, MutableList<Rect>>()
            for (line in screen.lines) {
                val value = canonical(line.text)
                val contactCandidate = value == normalized(contact) && (!hasTitle ||
                    (line.bounds.top >= 0 && line.bounds.bottom <= screen.height / 5))
                val relevant = contactCandidate || value == "发送" || value in INPUT_HINTS ||
                    value.contains("按住说话") || (line.bounds.bottom <= screen.height / 5 &&
                        value.matches(Regex(".*\\(\\d+\\).*")))
                if (!relevant) continue
                val boxes = grouped.getOrPut(value) { mutableListOf() }
                // Overlapping results from different recognizers describe one visible label.
                if (boxes.none { Rect.intersects(it, line.bounds) }) boxes.add(Rect(line.bounds))
            }
            return grouped
        }
        val before = detections(first)
        val after = detections(second)
        val tolerance = maxOf(4, minOf(first.width, first.height) / 100)
        for (value in before.keys + after.keys) {
            val old = before[value].orEmpty()
            val now = after[value].orEmpty()
            val critical = value == normalized(contact) || value.contains("按住说话") ||
                value.matches(Regex(".*\\(\\d+\\).*"))
            // Optional hints can disappear with cursor blinking or an OCR engine miss. The
            // title and voice/group markers must agree in both frames; production checks again.
            if (!critical && (old.isEmpty() || now.isEmpty())) continue
            if (old.size != now.size) return false
            val remaining = old.toMutableList()
            for (box in now) {
                val index = remaining.indexOfFirst {
                    kotlin.math.abs(it.centerX() - box.centerX()) <= tolerance &&
                        kotlin.math.abs(it.centerY() - box.centerY()) <= tolerance &&
                        kotlin.math.abs(it.width() - box.width()) <= tolerance &&
                        kotlin.math.abs(it.height() - box.height()) <= tolerance
                }
                if (index < 0) return false
                remaining.removeAt(index)
            }
        }
        return true
    }

    internal fun isTitle(screen: Screen, contact: String): Boolean = unique(screen.lines.filter {
        normalized(it.text) == normalized(contact) && it.bounds.top >= 0 && it.bounds.bottom <= screen.height / 5
    }).size == 1 && screen.lines.none {
        it.bounds.bottom <= screen.height / 5 && normalized(it.text).matches(Regex(".*\\(\\d+\\).*"))
    }

    internal fun unique(lines: List<OcrLine>): List<Rect> {
        val result = mutableListOf<Rect>()
        lines.forEach { line -> if (result.none { Rect.intersects(it, line.bounds) }) result.add(Rect(line.bounds)) }
        return result
    }

    internal fun normalized(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()

    internal fun tap(service: AccessibilityCoreService, display: Int, windowId: Int, x: Int, y: Int): Boolean {
        val windows = service.windowsOnAllDisplays[display].orEmpty()
        val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return false
        val root = app.root ?: return false
        val matches = try { app.id == windowId && root.windowId == windowId && root.packageName?.toString() == WECHAT }
            finally { root.recycle() }
        val bounds = Rect().also(app::getBoundsInScreen)
        if (!matches || !bounds.contains(x, y) || windows.any {
                it.id != app.id && Rect().also(it::getBoundsInScreen).contains(x, y)
            }) return false
        val latch = CountDownLatch(1)
        var accepted = false
        GestureController().click(x, y, { accepted = it; latch.countDown() }, display)
        return latch.await(10, TimeUnit.SECONDS) && accepted
    }

    private fun report(status: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
        putString("wechat_input_diagnostic", status)
    })

    private fun stop(status: String): Nothing {
        report(status)
        throw AssertionError("Diagnostic stopped: $status")
    }

    private companion object {
        const val WECHAT = "com.tencent.mm"
        val INPUT_HINTS = setOf("输入消息", "请输入消息", "发消息", "可按住转文字")
    }
}
