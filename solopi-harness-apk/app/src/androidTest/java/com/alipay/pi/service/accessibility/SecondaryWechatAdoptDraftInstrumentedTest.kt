package com.alipay.pi.service.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.Bitmap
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
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.SecondaryWechatManualSkill
import com.alipay.pi.skill.builtin.visibleWechatDraftRegions
import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.SecondaryReviewCoordinator
import com.alipay.pi.ui.chat.SecondaryReviewRegions
import com.alipay.pi.ui.chat.SecondarySendPreferences
import com.alipay.pi.ui.chat.WechatOcrLine
import com.alipay.pi.ui.chat.wechatSendPointMatches
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Recover one existing draft; never writes, clears, pastes, or retries. Sending needs a separate opt-in. */
@RunWith(AndroidJUnit4::class)
class SecondaryWechatAdoptDraftInstrumentedTest {
    @Test fun adoptExistingDraftAndOptionallySendOnce() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit adoption opt-in required", args.getString("enableWechatAdoptDiagnostic") == "true")
        val requiredArgs = listOf("wechatContact", "wechatText", "cursor_x", "cursor_y") +
            listOf("title", "draft").flatMap { prefix ->
                listOf("left", "top", "right", "bottom").map { edge -> "${prefix}_$edge" }
            }
        assumeTrue("Diagnostic arguments required", requiredArgs.all { args.getString(it) != null })
        val sendOption = args.getString("enableWechatSendDiagnostic")
        require(sendOption == null || sendOption == "true" || sendOption == "false") { "Invalid send option" }
        fun value(key: String, max: Int): String = requireNotNull(args.getString(key)).also {
            require(it.isNotBlank() && it.length <= max && it.none(Char::isISOControl)) { "Invalid diagnostic parameter" }
        }
        val contact = value("wechatContact", 200)
        val text = value("wechatText", 2_000)
        fun number(key: String): Int = requireNotNull(args.getString(key)?.toIntOrNull()).also {
            require(it >= 0) { "Invalid diagnostic geometry" }
        }
        fun rect(prefix: String) = ReviewRect(number("${prefix}_left"), number("${prefix}_top"),
            number("${prefix}_right"), number("${prefix}_bottom"))
        val original = SecondaryReviewRegions(rect("title"), rect("draft"))
        val cursorX = number("cursor_x")
        val cursorY = number("cursor_y")
        require(original.title.valid && original.draft.valid && cursorX < Int.MAX_VALUE && cursorY < Int.MAX_VALUE)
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
        val coordinator = SecondaryReviewCoordinator(SecondarySendPreferences(context))
        if (coordinator.sendUnresolved.value) fail("ADOPT_BLOCKED_UNRESOLVED_SEND")
        val oldFlag = service.serviceInfo.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0
        val adb = AdbManager(context)
        var flagChanged = false
        var control: DisplayControlContext? = null
        var sendAttempted = false
        try {
            instrumentation.runOnMainSync {
                val info = requireNotNull(service.serviceInfo)
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                service.serviceInfo = info
                flagChanged = true
            }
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
            var screen = diagnostic.stableScreen(service, display, ocr, "ADOPT_WAIT_WECHAT_SCREEN", contact)
                ?: fail("ADOPT_SCREEN_UNAVAILABLE")
            if (!diagnostic.isTitle(screen, contact)) {
                val candidates = diagnostic.unique(screen.lines.filter {
                    diagnostic.normalized(it.text) == diagnostic.normalized(contact) &&
                        it.bounds.top >= screen.height / 8 && it.bounds.bottom < screen.height * 9 / 10
                })
                if (candidates.size != 1) fail("ADOPT_CONTACT_NOT_UNIQUE")
                if (!diagnostic.tap(service, display, screen.windowId, candidates.single().centerX(), candidates.single().centerY())) {
                    fail("ADOPT_CONTACT_TOUCH_FAILED")
                }
                delay(700)
                screen = diagnostic.stableScreen(service, display, ocr, "ADOPT_WAIT_CHAT_SCREEN", contact)
                    ?: fail("ADOPT_CHAT_UNAVAILABLE")
            }
            if (!diagnostic.isTitle(screen, contact)) fail("ADOPT_TITLE_NOT_UNIQUE")
            val windows = service.windowsOnAllDisplays[display].orEmpty()
            val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
                ?: fail("ADOPT_WINDOW_UNAVAILABLE")
            if (app.id != screen.windowId) fail("ADOPT_WINDOW_CHANGED")
            val ime = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.singleOrNull()
                ?: fail("ADOPT_IME_UNAVAILABLE")
            fun review(bounds: Rect) = ReviewRect(bounds.left, bounds.top, bounds.right, bounds.bottom)
            val appBounds = review(Rect().also(app::getBoundsInScreen))
            val imeBounds = review(Rect().also(ime::getBoundsInScreen))
            val regions = visibleWechatDraftRegions(appBounds, original, listOf(imeBounds),
                ReviewRect(cursorX, cursorY, cursorX + 1, cursorY + 1)) ?: fail("ADOPT_GEOMETRY_UNVERIFIED")
            val area = buttonArea(appBounds, regions.draft, imeBounds) ?: fail("ADOPT_SEND_REGION_UNAVAILABLE")
            fun matchingButton(bounds: Rect): Boolean = bounds.centerX() in area.left until area.right &&
                bounds.centerY() in area.top until area.bottom &&
                !Rect.intersects(bounds, Rect(regions.draft.left, regions.draft.top, regions.draft.right, regions.draft.bottom))
            val fullButtons = diagnostic.unique(screen.lines.filter {
                diagnostic.normalized(it.text) == "发送" && matchingButton(it.bounds) &&
                    (it.confidence == null || it.confidence >= 0.4f)
            })
            reportCandidates("full_screen", fullButtons)
            val first = cropButtonProbe(service, display, screen.windowId, screen.width, screen.height,
                area, appBounds, imeBounds, regions.draft, ocr, diagnostic) ?: fail("ADOPT_CROP_OBSERVATION_UNAVAILABLE")
            reportCandidates("crop_first", first.buttons)
            delay(1_000)
            val second = cropButtonProbe(service, display, screen.windowId, screen.width, screen.height,
                area, appBounds, imeBounds, regions.draft, ocr, diagnostic) ?: fail("ADOPT_CROP_OBSERVATION_UNAVAILABLE")
            reportCandidates("crop_second", second.buttons)
            if (first.windows != second.windows || first.buttons.size != 1 || second.buttons.size != 1 ||
                !Rect.intersects(first.buttons.single(), second.buttons.single())) fail("ADOPT_SEND_BUTTON_NOT_UNIQUE")
            val button = second.buttons.single()
            if (!wechatSendPointMatches(first.lines, appBounds, regions.draft, button.centerX(), button.centerY()) ||
                !wechatSendPointMatches(second.lines, appBounds, regions.draft, button.centerX(), button.centerY())) {
                fail("ADOPT_SEND_BUTTON_CHANGED")
            }
            val parameters = JsonObject().apply {
                addProperty("contact", contact); addProperty("text", text)
                addProperty("x", button.centerX()); addProperty("y", button.centerY())
                for ((prefix, value) in listOf("title" to regions.title, "draft" to regions.draft)) {
                    addProperty("${prefix}_left", value.left); addProperty("${prefix}_top", value.top)
                    addProperty("${prefix}_right", value.right); addProperty("${prefix}_bottom", value.bottom)
                }
            }
            val skill = SecondaryWechatManualSkill(com.alipay.pi.testing.TestOperationGate())
            coordinator.start()
            val adopted = withContext(session + coordinator) {
                skill.execute(ToolCall("adopt-diagnostic", "secondary_wechat_adopt_draft", parameters))
            }
            reportTool("wechat_adopt_tool", adopted.content, adopted.isError, ADOPT_STATUSES)
            if (!success(adopted.content, adopted.isError)) fail("ADOPT_FAILED_DRAFT_UNCHANGED")
            report("ADOPTION_VERIFIED_NO_WRITE")
            if (sendOption == "true") {
                sendAttempted = true
                val sent = withContext(session + coordinator) {
                    skill.execute(ToolCall("adopt-diagnostic-send", "secondary_wechat_send_prepared", parameters))
                }
                reportTool("wechat_send_tool", sent.content, sent.isError, SEND_STATUSES)
                if (!success(sent.content, sent.isError)) fail("SEND_NOT_VERIFIED_DO_NOT_RETRY")
            }
        } finally {
            try {
                try { withContext(NonCancellable + Dispatchers.Main.immediate) { coordinator.stop() } }
                finally { withContext(NonCancellable) { control?.close() } }
            } finally {
                adb.disconnect()
                if (flagChanged) instrumentation.runOnMainSync {
                    service.serviceInfo?.let { info ->
                        info.flags = if (oldFlag) info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                            else info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR.inv()
                        service.serviceInfo = info
                    }
                }
                if (sendAttempted) report("SEND_ATTEMPTED_CHECK_WECHAT_DO_NOT_RETRY")
                else report("NO_SEND_ATTEMPTED")
                report("ADOPT_CLEANUP_FINISHED")
            }
            check(automation != null)
        }
    }

    private data class WindowState(val id: Int, val type: Int, val bounds: ReviewRect, val focused: Boolean)
    private data class CropProbe(val windows: List<WindowState>, val buttons: List<Rect>, val lines: List<WechatOcrLine>)

    private fun buttonArea(app: ReviewRect, draft: ReviewRect, ime: ReviewRect): Rect? {
        val height = draft.bottom - draft.top
        val left = maxOf(draft.right, app.left + (app.right - app.left) / 2)
        val top = maxOf(app.top, draft.top - height)
        val right = app.right
        val bottom = minOf(app.bottom, ime.top, draft.bottom + height)
        return Rect(left, top, right, bottom).takeUnless { it.isEmpty }
    }

    private suspend fun cropButtonProbe(service: AccessibilityCoreService, display: Int, windowId: Int,
                                        width: Int, height: Int, area: Rect, appBounds: ReviewRect,
                                        imeBounds: ReviewRect, draft: ReviewRect, ocr: LocalScreenOcr,
                                        diagnostic: SecondaryWechatInputDiagnosticInstrumentedTest): CropProbe? {
        fun windows(): List<WindowState>? {
            if (AccessibilityCoreService.instance !== service) return null
            val observed = service.windowsOnAllDisplays[display].orEmpty()
            val app = observed.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return null
            val ime = observed.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.singleOrNull() ?: return null
            val root = app.root ?: return null
            val matches = try { app.id == windowId && app.isFocused && root.windowId == windowId && root.packageName?.toString() == WECHAT }
                finally { root.recycle() }
            if (!matches) return null
            fun bounds(window: AccessibilityWindowInfo): ReviewRect = Rect().also(window::getBoundsInScreen).let {
                ReviewRect(it.left, it.top, it.right, it.bottom)
            }
            if (bounds(app) != appBounds || bounds(ime) != imeBounds) return null
            val areaBounds = ReviewRect(area.left, area.top, area.right, area.bottom)
            if (observed.any { it.id != app.id && bounds(it).intersects(areaBounds) }) return null
            return observed.map { WindowState(it.id, it.type, bounds(it), it.isFocused) }.sortedBy { it.id }
        }
        delay(1_000)
        val before = windows() ?: return null
        val requestedAt = SystemClock.uptimeMillis()
        val screenshot = service.takeTimedScreenshot(display) ?: return null
        try {
            val image = screenshot.bitmap
            if (screenshot.timestampMillis < requestedAt || screenshot.timestampMillis > SystemClock.uptimeMillis() ||
                image.width != width || image.height != height || !Rect(0, 0, width, height).contains(area) ||
                windows() != before || area.width().toLong() * area.height() * 4 > 16_000_000L) return null
            val crop = Bitmap.createBitmap(image, area.left, area.top, area.width(), area.height())
            try {
                val scaled = Bitmap.createScaledBitmap(crop, crop.width * 2, crop.height * 2, true)
                try {
                    val result = withTimeoutOrNull(10_000) { ocr.recognize(scaled) } ?: return null
                    if (result.status != OcrStatus.COMPLETE || windows() != before) return null
                    val lines = result.lines.filter { it.confidence == null || it.confidence >= 0.4f }.map { line ->
                        val rect = line.bounds
                        WechatOcrLine(line.text, ReviewRect(area.left + rect.left / 2, area.top + rect.top / 2,
                            area.left + (rect.right + 1) / 2, area.top + (rect.bottom + 1) / 2), line.engine.name)
                    }.filter { it.bounds.valid && it.bounds.left >= area.left && it.bounds.top >= area.top &&
                        it.bounds.right <= area.right && it.bounds.bottom <= area.bottom }
                    val candidates = mutableListOf<Rect>()
                    for (line in lines) {
                        if (diagnostic.normalized(line.text) != "发送") continue
                        val bounds = Rect(line.bounds.left, line.bounds.top, line.bounds.right, line.bounds.bottom)
                        if (Rect.intersects(bounds, Rect(draft.left, draft.top, draft.right, draft.bottom))) continue
                        if (candidates.none { Rect.intersects(it, bounds) }) candidates.add(bounds)
                    }
                    return CropProbe(before, candidates, lines)
                } finally { if (scaled !== crop) scaled.recycle() }
            } finally { if (crop !== image) crop.recycle() }
        } finally { screenshot.bitmap.recycle() }
    }

    private fun reportCandidates(stage: String, candidates: List<Rect>) {
        val result = JsonObject().apply {
            addProperty("stage", stage)
            addProperty("count", candidates.size)
            add("bounds", JsonArray().apply {
                candidates.forEach { rect -> add(JsonArray().apply {
                    add(rect.left); add(rect.top); add(rect.right); add(rect.bottom)
                }) }
            })
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("wechat_send_button_candidates", result.toString())
        })
    }

    private fun success(content: String, isError: Boolean): Boolean = !isError && runCatching {
        JsonParser.parseString(content).asJsonObject.get("success")?.asBoolean == true
    }.getOrDefault(false)

    private fun reportTool(key: String, content: String, isError: Boolean, allowed: Set<String>) {
        val raw = runCatching { JsonParser.parseString(content).asJsonObject.get("status")?.asString }.getOrNull()
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("${key}_status", raw?.takeIf { it in allowed } ?: "unrecognized_result")
            putBoolean("${key}_success", success(content, isError))
        })
    }
    private fun report(status: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
        putString("wechat_adopt_diagnostic", status)
    })
    private fun fail(status: String): Nothing { report(status); throw AssertionError("Diagnostic stopped: $status") }

    private companion object {
        const val WECHAT = "com.tencent.mm"
        val ADOPT_STATUSES = setOf("draft_verified_call_secondary_wechat_send_prepared", "send_unresolved_do_not_retry",
            "draft_adoption_changed", "draft_adoption_review_rejected", "draft_adoption_locked",
            "input_connection_unavailable", "wechat_window_unavailable", "review_unavailable")
        val SEND_STATUSES = setOf("sent_ocr_verified", "send_result_record_unavailable_check_wechat",
            "send_uncertain_do_not_retry", "send_rejected", "send_changed", "send_already_attempted",
            "prepared_message_changed", "send_point_overlaps_title_or_draft", "no_prepared_message")
    }
}
