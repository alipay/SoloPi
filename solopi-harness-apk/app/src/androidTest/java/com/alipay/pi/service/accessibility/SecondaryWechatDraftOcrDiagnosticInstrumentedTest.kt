package com.alipay.pi.service.accessibility

import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** Reads OCR state only: never clicks a draft or send button, enters text, or clears a draft. */
@RunWith(AndroidJUnit4::class)
class SecondaryWechatDraftOcrDiagnosticInstrumentedTest {
    @Test fun reportExistingDraftOcr() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit read diagnostic opt-in required", args.getString("enableWechatReadDiagnostic") == "true")
        val requiredArgs = listOf("wechatContact", "wechatText") +
            listOf("left", "top", "right", "bottom").map { "draft_$it" } +
            if (args.getString("enableWechatMessageReadDiagnostic") == "true")
                listOf("left", "top", "right", "bottom").map { "message_$it" } else emptyList()
        assumeTrue("Diagnostic arguments required", requiredArgs.all { args.getString(it) != null })
        val cropOption = args.getString("enableWechatDraftCrop")
        require(cropOption == null || cropOption == "true" || cropOption == "false") { "Invalid crop diagnostic option" }
        val messageOption = args.getString("enableWechatMessageReadDiagnostic")
        val messageCropOption = args.getString("enableWechatMessageCrop")
        val listCropOption = args.getString("enableWechatListCrop")
        require(messageOption == null || messageOption == "true" || messageOption == "false") { "Invalid message diagnostic option" }
        require(messageCropOption == null || messageCropOption == "true" || messageCropOption == "false") { "Invalid message crop option" }
        require(listCropOption == null || listCropOption == "true" || listCropOption == "false") { "Invalid list crop option" }
        require(messageCropOption != "true" || messageOption == "true") { "Message crop requires message diagnostic" }
        fun value(key: String, max: Int): String = requireNotNull(args.getString(key)).also {
            require(it.isNotBlank() && it.length <= max && it.none(Char::isISOControl)) { "Invalid diagnostic parameter" }
        }
        val contact = value("wechatContact", 200)
        val expected = value("wechatText", 2_000)
        fun edge(name: String): Int = requireNotNull(args.getString("draft_$name")?.toIntOrNull()).also {
            require(it >= 0) { "Invalid diagnostic geometry" }
        }
        val draft = Rect(edge("left"), edge("top"), edge("right"), edge("bottom"))
        require(!draft.isEmpty) { "Invalid diagnostic geometry" }
        val messageRegion = if (messageOption == "true") {
            fun messageEdge(name: String): Int = requireNotNull(args.getString("message_$name")?.toIntOrNull()).also {
                require(it >= 0) { "Invalid diagnostic geometry" }
            }
            Rect(messageEdge("left"), messageEdge("top"), messageEdge("right"), messageEdge("bottom")).also {
                require(!it.isEmpty) { "Invalid diagnostic geometry" }
            }
        } else null
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        require(instrumentation.context.packageName == "${context.packageName}.test")
        require(context.packageManager.checkSignatures(context.packageName, instrumentation.context.packageName) == PackageManager.SIGNATURE_MATCH)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) delay(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service unavailable" }
        val adb = AdbManager(context)
        var control: DisplayControlContext? = null
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toIntOrNull() ?: AdbManager.DEFAULT_PORT)
            check(adb.connectionState.value is AdbConnectionState.Connected) { "Paired internal ADB unavailable" }
            val session = DisplayControlContext(SecondaryDisplayManager(context, adb), SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS)
            control = session
            val display = session.displayId()
            val launcher = context.packageManager.getLaunchIntentForPackage(WECHAT) ?: error("WeChat launcher unavailable")
            check(session.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(launcher.component)) == 0) { "WeChat could not open on secondary display" }
            val diagnostic = SecondaryWechatInputDiagnosticInstrumentedTest()
            val ocr = LocalScreenOcr()
            var screen = diagnostic.stableScreen(service, display, ocr, "DRAFT_READ_WAIT_WECHAT_SCREEN", contact)
                ?: fail("DRAFT_READ_SCREEN_UNAVAILABLE")
            if (!diagnostic.isTitle(screen, contact)) {
                val candidates = diagnostic.unique(screen.lines.filter {
                    diagnostic.normalized(it.text) == diagnostic.normalized(contact) &&
                        it.bounds.top >= screen.height / 8 && it.bounds.bottom < screen.height * 9 / 10
                })
                if (candidates.size != 1) {
                    if (listCropOption == "true") {
                        val status = try {
                            saveStableListCapture(context, service, display, screen.windowId, screen.width, screen.height)
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { "SAVE_FAILED" }
                        instrumentation.sendStatus(0, Bundle().apply { putString("wechat_list_crop_status", status) })
                    }
                    fail("DRAFT_READ_CONTACT_NOT_UNIQUE")
                }
                if (!diagnostic.tap(service, display, screen.windowId, candidates.single().centerX(), candidates.single().centerY())) {
                    fail("DRAFT_READ_CONTACT_TOUCH_FAILED")
                }
                delay(700)
                screen = diagnostic.stableScreen(service, display, ocr, "DRAFT_READ_WAIT_CHAT_SCREEN", contact)
                    ?: fail("DRAFT_READ_CHAT_UNAVAILABLE")
            }
            if (!diagnostic.isTitle(screen, contact)) fail("DRAFT_READ_TITLE_NOT_UNIQUE")
            if (!Rect(0, 0, screen.width, screen.height).contains(draft)) fail("DRAFT_READ_REGION_INVALID")
            val windows = service.windowsOnAllDisplays[display].orEmpty()
            val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
                ?: fail("DRAFT_READ_WINDOW_UNAVAILABLE")
            val root = app.root
            val rootMatches = try { root?.packageName?.toString() == WECHAT && root.windowId == app.id }
                finally { root?.recycle() }
            if (app.id != screen.windowId || !rootMatches) fail("DRAFT_READ_WINDOW_CHANGED")
            val inputMethods = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val imeBounds = inputMethods.map { Rect().also(it::getBoundsInScreen) }
            if (imeBounds.any { it.isEmpty }) fail("DRAFT_READ_IME_BOUNDS_UNAVAILABLE")
            if (messageRegion != null) {
                val appBounds = Rect().also(app::getBoundsInScreen)
                val windowMetadata = JsonObject().apply {
                    addProperty("input_method_window_count", imeBounds.size)
                    addProperty("message_intersects_input_method", imeBounds.any { Rect.intersects(it, messageRegion) })
                    addProperty("message_intersects_draft", Rect.intersects(messageRegion, draft))
                    add("input_method_bounds", JsonArray().apply { imeBounds.forEach { add(bounds(it)) } })
                }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("wechat_message_window_observation", windowMetadata.toString())
                })
                if (!Rect(0, 0, screen.width, screen.height).contains(messageRegion) ||
                    !appBounds.contains(messageRegion) || messageRegion.top < screen.height / 5 || Rect.intersects(messageRegion, draft) ||
                    imeBounds.any { Rect.intersects(it, messageRegion) }) fail("MESSAGE_READ_REGION_UNAVAILABLE")
                val results = JsonObject().apply {
                    add("engines", JsonObject().apply {
                        for (engine in OcrEngine.entries) {
                            val boxes = mutableListOf<Rect>()
                            for (line in screen.lines) {
                                if (line.engine != engine || line.text != expected || !messageRegion.contains(line.bounds) ||
                                    Rect.intersects(line.bounds, draft) || (line.confidence != null && line.confidence < 0.4f)) continue
                                if (boxes.none { Rect.intersects(it, line.bounds) }) boxes.add(Rect(line.bounds))
                            }
                            add(engine.name, JsonObject().apply {
                                addProperty("exact_count", boxes.size)
                                add("exact_bounds", JsonArray().apply { boxes.forEach { add(bounds(it)) } })
                            })
                        }
                    })
                }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("wechat_message_ocr_diagnostic", "OBSERVED")
                    putString("wechat_message_ocr_result", results.toString())
                })
            }
            val output = JsonObject().apply {
                addProperty("window_matches", true)
                addProperty("window_focused", app.isFocused)
                addProperty("screen_width", screen.width)
                addProperty("screen_height", screen.height)
                addProperty("input_method_window_count", imeBounds.size)
                addProperty("region_intersects_input_method", imeBounds.any { Rect.intersects(it, draft) })
                add("input_method_bounds", JsonArray().apply { imeBounds.forEach { add(bounds(it)) } })
                add("engines", JsonObject().apply {
                    for (engine in OcrEngine.entries) {
                        val lines = screen.lines.filter { it.engine == engine && Rect.intersects(draft, it.bounds) &&
                            (it.confidence == null || it.confidence >= 0.4f) }
                        val contained = lines.filter { draft.contains(it.bounds) }
                        val crossing = lines.filterNot { draft.contains(it.bounds) }
                        fun exact(items: List<OcrLine>) = items.filter { it.text == expected }
                        fun prefix(items: List<OcrLine>) = items.filter { afterCursorPrefix(it.text) == expected && it.text != expected }
                        fun suffix(items: List<OcrLine>) = items.filter { afterCursorSuffix(it.text) == expected && it.text != expected }
                        val exactLines = exact(contained)
                        val cursor = prefix(contained)
                        val trailing = suffix(contained)
                        val crossingExact = exact(crossing)
                        val crossingPrefix = prefix(crossing)
                        val crossingSuffix = suffix(crossing)
                        add(engine.name, JsonObject().apply {
                            addProperty("exact_match", exactLines.isNotEmpty())
                            addProperty("cursor_prefix_match", cursor.isNotEmpty())
                            addProperty("cursor_suffix_match", trailing.isNotEmpty())
                            addProperty("crossing_exact_match", crossingExact.isNotEmpty())
                            addProperty("crossing_cursor_prefix_match", crossingPrefix.isNotEmpty())
                            addProperty("crossing_cursor_suffix_match", crossingSuffix.isNotEmpty())
                            add("exact_bounds", JsonArray().apply { exactLines.forEach { add(bounds(it.bounds)) } })
                            add("cursor_prefix_bounds", JsonArray().apply { cursor.forEach { add(bounds(it.bounds)) } })
                            add("cursor_suffix_bounds", JsonArray().apply { trailing.forEach { add(bounds(it.bounds)) } })
                            add("crossing_exact_bounds", JsonArray().apply { crossingExact.forEach { add(bounds(it.bounds)) } })
                            add("crossing_cursor_prefix_bounds", JsonArray().apply { crossingPrefix.forEach { add(bounds(it.bounds)) } })
                            add("crossing_cursor_suffix_bounds", JsonArray().apply { crossingSuffix.forEach { add(bounds(it.bounds)) } })
                        })
                    }
                })
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("wechat_draft_ocr_diagnostic", "OBSERVED")
                putString("wechat_draft_ocr_result", output.toString())
            })
            if (cropOption == "true") {
                val result = saveDraftCrop(context, service, display, screen.windowId, screen.width, screen.height, draft,
                    expected, ocr, "wechat_draft_diagnostic.png", recognize = true)
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("wechat_draft_crop_status", result.status)
                    result.ocr?.let { putString("wechat_draft_crop_ocr_result", it.toString()) }
                })
            }
            if (messageRegion != null && messageCropOption == "true") {
                val result = saveDraftCrop(context, service, display, screen.windowId, screen.width, screen.height, messageRegion,
                    expected, ocr, "wechat_message_diagnostic.png", recognize = false)
                instrumentation.sendStatus(0, Bundle().apply { putString("wechat_message_crop_status", result.status) })
            }
        } finally {
            try { withContext(NonCancellable) { control?.close() } }
            finally { adb.disconnect(); report("DRAFT_READ_CLEANUP_FINISHED") }
            check(automation != null)
        }
    }

    private fun afterCursorPrefix(text: String): String {
        if (text.isEmpty() || text.first() !in setOf('|', '│', '｜')) return text
        return text.substring(1).trimStart()
    }

    private data class CropResult(val status: String, val ocr: JsonObject? = null)

    /** Save only an unchanged application window; nothing from either full frame reaches disk. */
    private suspend fun saveStableListCapture(context: Context, service: AccessibilityCoreService, display: Int,
                                              windowId: Int, width: Int, height: Int): String {
        fun state(): List<Triple<Int, Int, Rect>>? {
            if (AccessibilityCoreService.instance !== service) return null
            val windows = service.windowsOnAllDisplays[display].orEmpty()
            val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return null
            val root = app.root ?: return null
            val matches = try { app.id == windowId && root.windowId == windowId && root.packageName?.toString() == WECHAT }
                finally { root.recycle() }
            if (!matches) return null
            val appBounds = Rect().also(app::getBoundsInScreen)
            if (appBounds.isEmpty || !Rect(0, 0, width, height).contains(appBounds) || windows.any {
                    it.id != app.id && Rect.intersects(appBounds, Rect().also(it::getBoundsInScreen))
                }) return null
            return windows.map { Triple(it.id, it.type, Rect().also(it::getBoundsInScreen)) }.sortedBy { it.first }
                .takeIf { it.all { window -> !window.third.isEmpty } }
        }
        suspend fun capture(expected: List<Triple<Int, Int, Rect>>): Bitmap? {
            val appBounds = expected.singleOrNull { it.first == windowId && it.second == AccessibilityWindowInfo.TYPE_APPLICATION }?.third ?: return null
            delay(1_000)
            val requestedAt = SystemClock.uptimeMillis()
            val frame = service.takeTimedScreenshot(display) ?: return null
            return try {
                if (frame.timestampMillis < requestedAt || frame.timestampMillis > SystemClock.uptimeMillis() ||
                    frame.bitmap.width != width || frame.bitmap.height != height || state() != expected) null
                else {
                    val selected = Bitmap.createBitmap(frame.bitmap, appBounds.left, appBounds.top, appBounds.width(), appBounds.height())
                    try { selected.copy(Bitmap.Config.ARGB_8888, false) }
                    finally { if (selected !== frame.bitmap) selected.recycle() }
                }
            } finally { frame.bitmap.recycle() }
        }
        val before = state() ?: return "WINDOW_UNAVAILABLE"
        val first = capture(before) ?: return "FRAME_UNAVAILABLE"
        try {
            val second = capture(before) ?: return "FRAME_UNAVAILABLE"
            try {
                if (!first.sameAs(second) || state() != before) return "FRAME_CHANGED"
                val temporary = File.createTempFile("wechat_list_crop_", ".tmp", context.cacheDir)
                try {
                    FileOutputStream(temporary).use { stream ->
                        check(second.compress(Bitmap.CompressFormat.PNG, 100, stream))
                        stream.flush()
                    }
                    if (state() != before) return "WINDOW_CHANGED"
                    return if (temporary.renameTo(File(context.cacheDir, "wechat_list_diagnostic.png"))) "SAVED" else "SAVE_FAILED"
                } finally { if (temporary.exists()) temporary.delete() }
            } finally { second.recycle() }
        } finally { first.recycle() }
    }

    /** A fresh capture is cropped in memory; only the original-sized crop reaches private cache. */
    private suspend fun saveDraftCrop(context: Context, service: AccessibilityCoreService, display: Int,
                                      windowId: Int, width: Int, height: Int, draft: Rect,
                                      expected: String, ocr: LocalScreenOcr, fileName: String, recognize: Boolean): CropResult {
        fun currentWindow(): List<Triple<Int, Int, Rect>>? {
            if (AccessibilityCoreService.instance !== service) return null
            val windows = service.windowsOnAllDisplays[display].orEmpty()
            val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return null
            val root = app.root ?: return null
            val matches = try { app.id == windowId && root.windowId == windowId && root.packageName?.toString() == WECHAT }
                finally { root.recycle() }
            return if (matches) windows.map { Triple(it.id, it.type, Rect().also(it::getBoundsInScreen)) }
                .sortedBy { it.first }.takeIf { it.all { window -> !window.third.isEmpty } } else null
        }
        delay(1_000) // Respect accessibility screenshot rate limits after OCR capture.
        val before = currentWindow() ?: return CropResult("WINDOW_UNAVAILABLE")
        val requestedAt = SystemClock.uptimeMillis()
        val frame = service.takeTimedScreenshot(display) ?: return CropResult("SCREENSHOT_UNAVAILABLE")
        return try {
            val image = frame.bitmap
            if (frame.timestampMillis < requestedAt || frame.timestampMillis > SystemClock.uptimeMillis() ||
                image.width != width || image.height != height || !Rect(0, 0, width, height).contains(draft) ||
                currentWindow() != before) return CropResult("SCREEN_CHANGED")
            val crop = Bitmap.createBitmap(image, draft.left, draft.top, draft.width(), draft.height())
            try {
                if (currentWindow() != before) return CropResult("SCREEN_CHANGED")
                val temporary = File.createTempFile("wechat_draft_crop_", ".tmp", context.cacheDir)
                try {
                    FileOutputStream(temporary).use { stream ->
                        check(crop.compress(Bitmap.CompressFormat.PNG, 100, stream))
                        stream.flush()
                    }
                    if (currentWindow() != before) return CropResult("SCREEN_CHANGED")
                    if (!temporary.renameTo(File(context.cacheDir, fileName))) return CropResult("SAVE_FAILED")
                    if (!recognize) return CropResult("SAVED")
                    val recognition = try { recognizeUpscaledCrop(crop, expected, ocr) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { JsonObject().apply { addProperty("status", "failed") } }
                    return CropResult("SAVED", recognition)
                } finally { if (temporary.exists()) temporary.delete() }
            } finally { if (crop !== image) crop.recycle() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            CropResult("SAVE_FAILED")
        } finally { frame.bitmap.recycle() }
    }

    private suspend fun recognizeUpscaledCrop(crop: Bitmap, expected: String, ocr: LocalScreenOcr): JsonObject {
        val width = crop.width.toLong() * 2
        val height = crop.height.toLong() * 2
        if (width > Int.MAX_VALUE || height > Int.MAX_VALUE || width * height > 16_000_000L) {
            return JsonObject().apply { addProperty("status", "too_large") }
        }
        val enlarged = Bitmap.createScaledBitmap(crop, width.toInt(), height.toInt(), true)
        return try {
            val result = withTimeoutOrNull(10_000L) { ocr.recognize(enlarged) }
                ?: return JsonObject().apply { addProperty("status", "timeout") }
            JsonObject().apply {
                addProperty("status", result.status.name.lowercase())
                add("engines", JsonObject().apply {
                    for (engine in OcrEngine.entries) {
                        val lines = result.lines.filter { it.engine == engine && (it.confidence == null || it.confidence >= 0.4f) }
                        add(engine.name, JsonObject().apply {
                            addProperty("exact_match", lines.any { it.text == expected })
                            addProperty("cursor_prefix_match", lines.any { it.text != expected && afterCursorPrefix(it.text) == expected })
                            addProperty("cursor_suffix_match", lines.any { it.text != expected && afterCursorSuffix(it.text) == expected })
                        })
                    }
                })
            }
        } finally { if (enlarged !== crop) enlarged.recycle() }
    }

    private fun afterCursorSuffix(text: String): String {
        if (text.isEmpty() || text.last() !in setOf('|', '│', '｜')) return text
        return text.dropLast(1).trimEnd()
    }

    private fun bounds(rect: Rect) = JsonArray().apply {
        add(rect.left); add(rect.top); add(rect.right); add(rect.bottom)
    }

    private fun report(status: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
        putString("wechat_draft_ocr_diagnostic", status)
    })
    private fun fail(status: String): Nothing { report(status); throw AssertionError("Diagnostic stopped: $status") }

    private companion object { const val WECHAT = "com.tencent.mm" }
}
