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
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.SecondaryWechatManualSkill
import com.alipay.pi.skill.builtin.visibleWechatDraftRegions
import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.SecondaryReviewRegions
import com.alipay.pi.ui.chat.SecondaryReviewCoordinator
import com.alipay.pi.ui.chat.SecondarySendPreferences
import com.alipay.pi.ui.chat.WechatOcrLine
import com.alipay.pi.ui.chat.wechatDraftMatches
import com.alipay.pi.ui.chat.wechatSendPointMatches
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicitly enabled diagnostic: writes a caller-supplied draft; sending requires a second opt-in. */
@RunWith(AndroidJUnit4::class)
class SecondaryWechatWriteInstrumentedTest {
    @Test fun prepareAndWriteCallerDraft() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit write diagnostic opt-in required", args.getString("enableWechatWriteDiagnostic") == "true")
        val requiredArgs = listOf("wechatContact", "wechatText") + listOf("before", "after").flatMap { prefix ->
            listOf("x", "y", "title_left", "title_top", "title_right", "title_bottom",
                "draft_left", "draft_top", "draft_right", "draft_bottom").map { "${prefix}_$it" }
        }
        assumeTrue("Diagnostic arguments required", requiredArgs.all { args.getString(it) != null })
        val sendOption = args.getString("enableWechatSendDiagnostic")
        require(sendOption == null || sendOption == "true" || sendOption == "false") { "Invalid send diagnostic option" }
        val sendEnabled = sendOption == "true"
        fun userValue(key: String, max: Int): String = requireNotNull(args.getString(key)).also {
            require(it.isNotBlank() && it.length <= max && it.none(Char::isISOControl)) { "Invalid diagnostic parameter" }
        }
        val contact = userValue("wechatContact", 200)
        val text = userValue("wechatText", 2_000)
        // Rectangles and points are caller-observed original display pixels for each stage.
        fun stage(prefix: String): JsonObject = JsonObject().apply {
            for (name in listOf("x", "y", "title_left", "title_top", "title_right", "title_bottom",
                "draft_left", "draft_top", "draft_right", "draft_bottom")) {
                val value = args.getString("${prefix}_$name")?.toIntOrNull()
                require(value != null && value >= 0) { "Missing or invalid diagnostic geometry" }
                addProperty(name, value)
            }
        }
        val beforeArgs = stage("before")
        val afterArgs = stage("after")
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
        val oldFlag = service.serviceInfo.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0
        val adb = AdbManager(context)
        var flagChanged = false
        var control: DisplayControlContext? = null
        val coordinator = SecondaryReviewCoordinator(SecondarySendPreferences(context))
        var writeAttempted = false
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
            val sessionControl = DisplayControlContext(SecondaryDisplayManager(context, adb), SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS)
            control = sessionControl
            val display = sessionControl.displayId()
            val launch = context.packageManager.getLaunchIntentForPackage(WECHAT) ?: error("WeChat launcher unavailable")
            check(sessionControl.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(launch.component)) == 0) { "WeChat could not open on secondary display" }
            val diagnostic = SecondaryWechatInputDiagnosticInstrumentedTest()
            val ocr = LocalScreenOcr()
            var screen = diagnostic.stableScreen(service, display, ocr, "WRITE_WAIT_WECHAT_SCREEN", contact)
                ?: fail("WRITE_SCREEN_UNAVAILABLE")
            if (!diagnostic.isTitle(screen, contact)) {
                val candidates = diagnostic.unique(screen.lines.filter {
                    diagnostic.normalized(it.text) == diagnostic.normalized(contact) &&
                        it.bounds.top >= screen.height / 8 && it.bounds.bottom < screen.height * 9 / 10
                })
                if (candidates.size != 1) fail("WRITE_CONTACT_NOT_UNIQUE")
                if (!diagnostic.tap(service, display, screen.windowId, candidates.single().centerX(), candidates.single().centerY())) {
                    fail("WRITE_CONTACT_TOUCH_FAILED")
                }
                delay(700)
                screen = diagnostic.stableScreen(service, display, ocr, "WRITE_WAIT_CHAT_SCREEN", contact)
                    ?: fail("WRITE_CHAT_UNAVAILABLE")
            }
            if (!validateScreen(diagnostic, screen, contact, beforeArgs, service, display, false)) fail("WRITE_BEFORE_GEOMETRY_UNVERIFIED")
            val skill = SecondaryWechatManualSkill(com.alipay.pi.testing.TestOperationGate())
            coordinator.start()
            beforeArgs.addProperty("contact", contact)
            beforeArgs.addProperty("text", text)
            val focus = withContext(sessionControl + coordinator) {
                skill.execute(ToolCall("write-diagnostic-focus", "secondary_wechat_prepare_message", beforeArgs))
            }
            if (!success(focus.content, focus.isError)) fail("PREPARE_FAILED_NO_DRAFT_WRITE")
            report("PREPARE_VERIFIED")
            val focused = diagnostic.stableScreen(service, display, ocr, "WRITE_WAIT_FOCUSED_SCREEN", contact)
                ?: fail("WRITE_FOCUSED_SCREEN_UNAVAILABLE")
            if (!validateScreen(diagnostic, focused, contact, afterArgs, service, display, true)) fail("WRITE_AFTER_GEOMETRY_UNVERIFIED")
            writeAttempted = true
            val written = withContext(sessionControl + coordinator) {
                skill.execute(ToolCall("write-diagnostic-input", "secondary_wechat_write_message", afterArgs))
            }
            if (!success(written.content, written.isError)) fail("WRITE_UNCERTAIN_DRAFT_MAY_EXIST")
            report("INPUT_VERIFIED_DRAFT_REMAINS")
            if (sendEnabled) {
                val ready = diagnostic.stableScreen(service, display, ocr, "SEND_WAIT_DRAFT_SCREEN", contact)
                    ?: fail("SEND_SCREEN_UNAVAILABLE_DRAFT_REMAINS")
                if (!diagnostic.isTitle(ready, contact)) fail("SEND_CONTACT_UNVERIFIED_DRAFT_REMAINS")
                val windows = service.windowsOnAllDisplays[display].orEmpty()
                val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
                    ?: fail("SEND_WINDOW_UNAVAILABLE_DRAFT_REMAINS")
                if (app.id != ready.windowId) fail("SEND_WINDOW_CHANGED_DRAFT_REMAINS")
                val ime = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.singleOrNull()
                    ?: fail("SEND_IME_UNAVAILABLE_DRAFT_REMAINS")
                fun rect(prefix: String) = ReviewRect(afterArgs.get("${prefix}_left").asInt,
                    afterArgs.get("${prefix}_top").asInt, afterArgs.get("${prefix}_right").asInt,
                    afterArgs.get("${prefix}_bottom").asInt)
                fun review(rect: Rect) = ReviewRect(rect.left, rect.top, rect.right, rect.bottom)
                val appBounds = review(Rect().also(app::getBoundsInScreen))
                val imeBounds = review(Rect().also(ime::getBoundsInScreen))
                val pointX = afterArgs.get("x").asInt
                val pointY = afterArgs.get("y").asInt
                val regions = visibleWechatDraftRegions(appBounds, SecondaryReviewRegions(rect("title"), rect("draft")),
                    listOf(imeBounds), ReviewRect(pointX, pointY, pointX + 1, pointY + 1))
                    ?: fail("SEND_GEOMETRY_UNVERIFIED_DRAFT_REMAINS")
                val lines = ready.lines.filter { it.confidence == null || it.confidence >= 0.4f }.map {
                    WechatOcrLine(it.text, review(it.bounds), it.engine.name)
                }
                if (!wechatDraftMatches(lines, regions.draft, text)) fail("SEND_DRAFT_UNVERIFIED_DRAFT_REMAINS")
                val candidates = diagnostic.unique(ready.lines.filter { diagnostic.normalized(it.text) == "发送" &&
                    wechatSendPointMatches(lines, appBounds, regions.draft, it.bounds.centerX(), it.bounds.centerY()) })
                if (candidates.size != 1) fail("SEND_BUTTON_NOT_UNIQUE_DRAFT_REMAINS")
                val sendArgs = afterArgs.deepCopy().apply {
                    addProperty("x", candidates.single().centerX())
                    addProperty("y", candidates.single().centerY())
                    addProperty("draft_left", regions.draft.left)
                    addProperty("draft_top", regions.draft.top)
                    addProperty("draft_right", regions.draft.right)
                    addProperty("draft_bottom", regions.draft.bottom)
                }
                sendAttempted = true
                val sent = withContext(sessionControl + coordinator) {
                    skill.execute(ToolCall("write-diagnostic-send", "secondary_wechat_send_prepared", sendArgs))
                }
                val allowedStatuses = setOf("sent_ocr_verified", "send_result_record_unavailable_check_wechat",
                    "send_uncertain_do_not_retry", "send_rejected", "send_changed", "send_already_attempted",
                    "prepared_message_changed", "send_point_overlaps_title_or_draft", "no_prepared_message")
                val rawStatus = runCatching { JsonParser.parseString(sent.content).asJsonObject.get("status")?.asString }.getOrNull()
                val status = rawStatus?.takeIf { it in allowedStatuses } ?: "unrecognized_result"
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("wechat_send_tool_status", status)
                    putBoolean("wechat_send_tool_success", success(sent.content, sent.isError))
                })
                if (!success(sent.content, sent.isError)) fail("SEND_NOT_VERIFIED_DO_NOT_RETRY")
            }
        } finally {
            try {
                try {
                    withContext(NonCancellable + Dispatchers.Main.immediate) { coordinator.stop() }
                } finally {
                    withContext(NonCancellable) { control?.close() }
                }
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
                else if (writeAttempted) report("DRAFT_MAY_REMAIN_NOT_SENT")
                report("CLEANUP_FINISHED")
            }
            check(automation != null)
        }
    }

    private fun validateScreen(diagnostic: SecondaryWechatInputDiagnosticInstrumentedTest,
                               screen: SecondaryWechatInputDiagnosticInstrumentedTest.Screen,
                               contact: String, args: JsonObject, service: AccessibilityCoreService,
                               displayId: Int, focused: Boolean): Boolean {
        if (!diagnostic.isTitle(screen, contact)) return false
        fun rect(prefix: String): Rect = Rect(args.get("${prefix}_left").asInt, args.get("${prefix}_top").asInt,
            args.get("${prefix}_right").asInt, args.get("${prefix}_bottom").asInt)
        val title = rect("title")
        val draft = rect("draft")
        val display = Rect(0, 0, screen.width, screen.height)
        if (title.isEmpty || draft.isEmpty || !display.contains(title) || !display.contains(draft) ||
            Rect.intersects(title, draft) || !draft.contains(args.get("x").asInt, args.get("y").asInt)) return false
        val names = diagnostic.unique(screen.lines.filter {
            diagnostic.normalized(it.text) == diagnostic.normalized(contact) && title.contains(it.bounds)
        })
        if (names.size != 1) return false
        val visibleDraft = if (focused) {
            val windows = service.windowsOnAllDisplays[displayId].orEmpty()
            val app = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return false
            if (app.id != screen.windowId) return false
            val keyboard = windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.singleOrNull() ?: return false
            val appRect = Rect().also(app::getBoundsInScreen)
            val imeRect = Rect().also(keyboard::getBoundsInScreen)
            fun review(rect: Rect) = ReviewRect(rect.left, rect.top, rect.right, rect.bottom)
            val x = args.get("x").asInt
            val y = args.get("y").asInt
            val region = visibleWechatDraftRegions(review(appRect), SecondaryReviewRegions(review(title), review(draft)),
                listOf(review(imeRect)), ReviewRect(x, y, x + 1, y + 1)) ?: return false
            Rect(region.draft.left, region.draft.top, region.draft.right, region.draft.bottom)
        } else draft
        val lines = screen.lines.filter { Rect.intersects(visibleDraft, it.bounds) }
        val hints = diagnostic.unique(lines.filter {
            diagnostic.normalized(it.text).removePrefix("|").trim() in INPUT_HINTS && visibleDraft.contains(it.bounds)
        })
        if (!focused && hints.size != 1) return false
        return lines.all {
            val value = diagnostic.normalized(it.text).replace("|", "").replace("│", "").trim()
            value.isEmpty() || value in INPUT_HINTS
        }
    }

    private fun success(content: String, isError: Boolean): Boolean = !isError && runCatching {
        JsonParser.parseString(content).asJsonObject.get("success")?.asBoolean == true
    }.getOrDefault(false)

    private fun report(status: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
        putString("wechat_write_diagnostic", status)
    })
    private fun fail(status: String): Nothing { report(status); throw AssertionError("Diagnostic stopped: $status") }

    private companion object {
        const val WECHAT = "com.tencent.mm"
        val INPUT_HINTS = setOf("输入消息", "请输入消息", "发消息", "可按住转文字")
    }
}
