package com.alipay.pi.service.accessibility

import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.SecondaryWechatManualSkill
import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.ui.chat.SecondaryReviewCoordinator
import com.alipay.pi.ui.chat.SecondaryReviewDetails
import com.alipay.pi.ui.chat.SecondaryReviewResult
import com.alipay.pi.ui.chat.SecondaryReviewStage
import com.alipay.pi.ui.chat.SecondaryWechatOcrReview
import com.alipay.pi.ui.chat.SecondaryWechatUserIntent
import com.alipay.pi.ui.chat.ReviewRect
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opens and focuses the selected chat for a live geometry check. Never writes or sends. */
@RunWith(AndroidJUnit4::class)
class SecondaryWechatComposerInstrumentedTest {
    @Test fun findsCurrentComposerBeforeAndAfterFocusWithoutCoordinates() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        assumeTrue(arguments.getString("disposableWechatComposer") == "1")
        val contact = requireNotNull(arguments.getString("wechatContact"))
        val existingDraft = arguments.getString("wechatExistingDraft")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        require(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val service = withTimeout(30_000) {
            while (AccessibilityCoreService.instance == null || !app.adbManager.isLocalConnected) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val control = DisplayControlContext(SecondaryDisplayManager(app, app.adbManager), SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS)
        val review = SecondaryReviewCoordinator()
        val text = "输入框预检"
        val params = JsonObject().apply {
            addProperty("contact", contact)
            addProperty("text", text)
        }
        fun report(stage: String) = instrumentation.sendStatus(0, Bundle().apply { putString("wechat_composer", stage) })
        try {
            val display = control.displayId()
            val launcher = requireNotNull(app.packageManager.getLaunchIntentForPackage("com.tencent.mm"))
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(launcher.component)
            check(control.startActivity(intent) == 0)
            val diagnostic = SecondaryWechatInputDiagnosticInstrumentedTest()
            val ocr = LocalScreenOcr()
            var screen = requireNotNull(diagnostic.stableScreen(service, display, ocr, "COMPOSER", contact))
            val labels = screen.lines.map { diagnostic.normalized(it.text) }.toSet()
            if (labels.containsAll(listOf("微信", "通讯录", "发现", "我"))) {
                val candidates = diagnostic.unique(screen.lines.filter {
                    val title = diagnostic.normalized(it.text)
                    (title == contact || title.endsWith("($contact)")) &&
                        it.bounds.top >= screen.height / 11 && it.bounds.bottom < screen.height * 9 / 10
                })
                val row = candidates.single()
                check(diagnostic.tap(service, display, screen.windowId, row.centerX(), row.centerY()))
                screen = requireNotNull(diagnostic.stableScreen(service, display, ocr, "COMPOSER_CHAT", contact))
            }
            withContext(control + review + SecondaryWechatUserIntent("在微信给${contact}发消息：$text")) {
                val locator = SecondaryWechatOcrReview()
                if (existingDraft != null) {
                    val ready = requireNotNull(locator.locateComposer(screen.windowId, contact, locateSend = true)) {
                        "Send control discovery: ${locator.failureReason}"
                    }
                    val result = locator.observe(screen.windowId,
                        SecondaryReviewDetails(SecondaryReviewStage.BEFORE_SEND, ready.contact, existingDraft, ready.x, ready.y),
                        ready.regions, verifyComposer = true)
                    check(result == SecondaryReviewResult.CONFIRMED) { "Draft review: ${locator.failureReason}" }
                    report("existing_draft_verified_without_sending")
                    return@withContext
                }
                requireNotNull(locator.locateComposer(screen.windowId, contact, locateSend = false)) {
                    "Open the selected chat with its keyboard closed before this diagnostic"
                }
                report("located_before_focus")
                review.start()
                val skill = SecondaryWechatManualSkill(TestOperationGate())
                val prepared = skill.execute(ToolCall("composer-prepare", "secondary_wechat_prepare_message", params))
                val status = JsonParser.parseString(prepared.content).asJsonObject.get("status")?.asString
                check(!prepared.isError) { "Focus stage failed: $status" }
                val focused = requireNotNull(locator.locateComposer(screen.windowId, contact, locateSend = false))
                check(focused.regions.draft.contains(ReviewRect(focused.x, focused.y, focused.x + 1, focused.y + 1)))
                report("located_after_focus")
            }
        } finally {
            withContext(NonCancellable) {
                review.stop()
                control.close()
            }
        }
    }
}
