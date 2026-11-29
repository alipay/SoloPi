package com.alipay.pi.service.accessibility

import android.app.Activity
import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.display.SecondaryDisplaySession
import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.SecondaryReviewRegions
import com.alipay.pi.ui.chat.WechatEvidenceFrame
import com.alipay.pi.ui.chat.WechatOcrLine
import com.alipay.pi.ui.chat.WechatReviewDiagnostic
import com.alipay.pi.ui.chat.evaluateWechatAfterSendEvidence
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.resume

/** The signed test-only fixture is loaded in its own process without the app's Kotlin runtime. */
internal fun setVisualOcrFixtureContent(activity: Activity, mode: String) {
    if (!"new".equals(mode) && !"unresponsive".equals(mode) && !"old".equals(mode) && !"scroll".equals(mode)) {
        throw IllegalArgumentException("Unsupported fixture mode")
    }
    val root = FrameLayout(activity)
    root.setBackgroundColor(Color.WHITE)
    val marker = TextView(activity)
    marker.text = "FIXTURE"
    marker.textSize = 24f
    marker.setTextColor(Color.BLACK)
    val markerParams = FrameLayout.LayoutParams(400, 80)
    markerParams.topMargin = 80
    markerParams.leftMargin = 30
    root.addView(marker, markerParams)
    val anchor = TextView(activity)
    anchor.text = "稳定锚点"
    anchor.textSize = 32f
    anchor.setTextColor(Color.BLACK)
    val anchorParams = FrameLayout.LayoutParams(420, 110)
    anchorParams.topMargin = 500
    anchorParams.leftMargin = 600
    root.addView(anchor, anchorParams)
    val bubble = TextView(activity)
    bubble.text = "测试消息"
    bubble.textSize = 32f
    bubble.setTextColor(Color.BLACK)
    bubble.setBackgroundColor(Color.LTGRAY)
    bubble.visibility = if ("old".equals(mode)) View.VISIBLE else View.INVISIBLE
    val bubbleParams = FrameLayout.LayoutParams(420, 110)
    bubbleParams.topMargin = 800
    bubbleParams.leftMargin = 600
    root.addView(bubble, bubbleParams)
    val draft = TextView(activity)
    draft.text = "测试消息"
    draft.textSize = 32f
    draft.setTextColor(Color.BLACK)
    draft.setBackgroundColor(Color.YELLOW)
    draft.contentDescription = "visual-fixture-draft"
    val draftParams = FrameLayout.LayoutParams(560, 110)
    draftParams.topMargin = 1500
    draftParams.leftMargin = 50
    root.addView(draft, draftParams)
    val button = TextView(activity)
    button.text = "操作"
    button.textSize = 28f
    button.setTextColor(Color.WHITE)
    button.setBackgroundColor(Color.BLUE)
    val buttonParams = FrameLayout.LayoutParams(180, 110)
    buttonParams.topMargin = 1500
    buttonParams.leftMargin = 700
    root.addView(button, buttonParams)
    val controller = VisualOcrFixtureController(mode, marker, anchor, bubble, draft, button)
    button.setOnTouchListener(controller)
    activity.setContentView(root)
    button.postDelayed(controller, 1_000)
}

private class VisualOcrFixtureController(
    private val mode: String, private val marker: TextView, private val anchor: TextView,
    private val bubble: TextView, private val draft: TextView, private val button: TextView,
) : View.OnTouchListener, Runnable {
    private var touches = 0
    override fun run() { report("ready") }
    private fun report(state: String) {
        val point = IntArray(2)
        button.getLocationOnScreen(point)
        marker.contentDescription = StringBuilder("visual-fixture:").append(state).append(':')
            .append(point[0] + button.width / 2).append(':').append(point[1] + button.height / 2)
            .append(':').append(touches).toString()
    }
    override fun onTouch(view: View?, event: MotionEvent?): Boolean {
        if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            touches++
            if ("new".equals(mode)) {
                draft.visibility = View.INVISIBLE
                bubble.visibility = View.VISIBLE
                report("new")
            } else if ("old".equals(mode)) {
                draft.visibility = View.INVISIBLE
                report("old")
            } else if ("scroll".equals(mode)) {
                draft.visibility = View.INVISIBLE
                bubble.visibility = View.VISIBLE
                anchor.translationY = 120f
                report("scroll")
            } else report("unresponsive")
        }
        return true
    }
}

/** Uses real fixture screenshots and local OCR with the production pure visual evaluator. */
@RunWith(AndroidJUnit4::class)
class SecondaryVisualOcrEvidenceInstrumentedTest {
    @Test fun stationaryAnchorAndNewBubbleCanBeConfirmed() = runBlocking { runFixture("new", true) }
    @Test fun unresponsiveButtonCannotBeConfirmed() = runBlocking { runFixture("unresponsive", false) }
    @Test fun oldSameTextCannotBeConfirmed() = runBlocking { runFixture("old", false) }
    @Test fun oldTextAppearingAfterScrollCannotBeConfirmed() = runBlocking { runFixture("scroll", false) }

    private data class Captured(val bitmap: Bitmap, val lines: List<WechatOcrLine>)

    private suspend fun runFixture(mode: String, expectConfirmed: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val fixturePackage = instrumentation.context.packageName
        require(fixturePackage == "${context.packageName}.test")
        require(context.packageManager.checkSignatures(context.packageName, fixturePackage) == PackageManager.SIGNATURE_MATCH)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val args = InstrumentationRegistry.getArguments()
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) delay(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service unavailable" }
        val primary = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
        val adb = AdbManager(context)
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toIntOrNull() ?: AdbManager.DEFAULT_PORT)
            check(adb.connectionState.value is AdbConnectionState.Connected) { "Paired internal ADB unavailable" }
            val session = SecondaryDisplayManager(context, adb).start(SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS).getOrThrow()
            var taskId = -1
            var launched = false
            var failure: Throwable? = null
            try {
                assertEquals("Existing fixture must not be disturbed", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://visual-ocr-fixture/$mode"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals(0, session.startActivity(intent))
                val taskDeadline = SystemClock.uptimeMillis() + 10_000
                do {
                    taskId = session.fixtureTaskId()
                    if (taskId < 0) delay(100)
                } while (taskId < 0 && SystemClock.uptimeMillis() < taskDeadline)
                assertTrue("Fixture task unavailable", taskId >= 0)
                val ready = awaitMarker(service, session.displayId, fixturePackage, "ready")
                assertEquals("0", ready[4])
                val appBounds = appBounds(service, session.displayId, fixturePackage)
                val draftBounds = nodeBounds(service, session.displayId, fixturePackage, "visual-fixture-draft")
                val app = review(appBounds)
                val regions = SecondaryReviewRegions(
                    ReviewRect(app.left, app.top, app.right, app.top + (app.bottom - app.top) / 5),
                    review(draftBounds),
                )
                val ocr = LocalScreenOcr()
                val captured = mutableListOf<Captured>()
                try {
                    val before = capture(service, session, taskId, fixturePackage, appBounds, ocr).also { captured.add(it) }
                    assertEquals("Fixture task changed before dispatch", taskId, session.fixtureTaskId())
                    val tapped = withTimeoutOrNull(5_000L) {
                        suspendCancellableCoroutine { continuation ->
                            GestureController().click(ready[2].toInt(), ready[3].toInt(), {
                                if (continuation.isActive) continuation.resume(it)
                            }, session.displayId)
                        }
                    }
                    assertTrue("Fixture touch was not dispatched", tapped == true)
                    assertEquals("1", awaitMarker(service, session.displayId, fixturePackage, mode)[4])
                    val first = capture(service, session, taskId, fixturePackage, appBounds, ocr).also { captured.add(it) }
                    val second = capture(service, session, taskId, fixturePackage, appBounds, ocr).also { captured.add(it) }
                    assertEquals("Fixture task changed after capture", taskId, session.fixtureTaskId())
                    val frames = mapOf(WechatEvidenceFrame.BEFORE_SEND to before.bitmap,
                        WechatEvidenceFrame.FIRST_AFTER to first.bitmap, WechatEvidenceFrame.SECOND_AFTER to second.bitmap)
                    val result = evaluateWechatAfterSendEvidence(before.lines, first.lines, second.lines, app, regions,
                        "测试消息", baselineImageAvailable = true) { a, b, areas ->
                        val left = frames[a] ?: return@evaluateWechatAfterSendEvidence null
                        val right = frames[b] ?: return@evaluateWechatAfterSendEvidence null
                        samePixels(left, right, areas)
                    }
                    if (expectConfirmed) assertEquals("Actual local OCR and pixels must prove new fixture bubble",
                        WechatReviewDiagnostic.CONFIRMED, result)
                    else assertNotEquals("A changed fixture alone must not prove delivery", WechatReviewDiagnostic.CONFIRMED, result)
                } finally { captured.forEach { it.bitmap.recycle() } }
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                var closed = !launched
                try {
                    if (taskId >= 0 && session.fixtureTaskId() == taskId) session.focusFixtureTask()
                    repeat(4) {
                        val current = session.fixtureTaskId()
                        if (current == -1) closed = true
                        else if (!closed && taskId >= 0 && current == taskId) {
                            session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                            delay(500)
                        }
                    }
                    closed = closed || session.fixtureTaskId() == -1
                } finally { session.release() }
                val cleanup = runCatching {
                    assertTrue("Fixture task cleanup not confirmed", closed)
                    assertEquals("Primary display not restored", primary, activePackage(service, Display.DEFAULT_DISPLAY))
                }.exceptionOrNull()
                if (cleanup != null) { if (failure != null) failure.addSuppressed(cleanup) else throw cleanup }
            }
        } finally { adb.disconnect(); check(automation != null) }
    }

    private suspend fun capture(service: AccessibilityCoreService, session: SecondaryDisplaySession, taskId: Int,
                                fixturePackage: String, expectedBounds: Rect, ocr: LocalScreenOcr): Captured {
        val display = session.displayId
        delay(1_000)
        assertEquals("Fixture task changed before capture", taskId, session.fixtureTaskId())
        assertEquals("Fixture window changed before capture", expectedBounds, appBounds(service, display, fixturePackage))
        val requested = SystemClock.uptimeMillis()
        val frame = requireNotNull(service.takeTimedScreenshot(display)) { "Fixture screenshot unavailable" }
        try {
            require(frame.timestampMillis >= requested && frame.timestampMillis <= SystemClock.uptimeMillis())
            val result = withTimeoutOrNull(10_000) { ocr.recognize(frame.bitmap) }
            check(result?.status == OcrStatus.COMPLETE) { "Fixture OCR unavailable" }
            assertEquals("Fixture task changed during capture", taskId, session.fixtureTaskId())
            assertEquals("Fixture window changed during capture", expectedBounds, appBounds(service, display, fixturePackage))
            return Captured(frame.bitmap, result.lines.filter { it.confidence == null || it.confidence >= 0.4f }.map {
                WechatOcrLine(it.text, review(it.bounds), it.engine.name)
            })
        } catch (t: Throwable) { frame.bitmap.recycle(); throw t }
    }

    private fun samePixels(first: Bitmap, second: Bitmap, regions: List<ReviewRect>): Boolean? {
        if (first.width != second.width || first.height != second.height) return null
        for (region in regions) {
            if (!region.valid || region.left < 0 || region.top < 0 || region.right > first.width || region.bottom > first.height) return null
            val a = IntArray(region.right - region.left)
            val b = IntArray(a.size)
            for (y in region.top until region.bottom) {
                first.getPixels(a, 0, a.size, region.left, y, a.size, 1)
                second.getPixels(b, 0, b.size, region.left, y, b.size, 1)
                if (!a.contentEquals(b)) return false
            }
        }
        return true
    }

    private fun review(rect: Rect) = ReviewRect(rect.left, rect.top, rect.right, rect.bottom)
    private fun activePackage(service: AccessibilityCoreService, display: Int): String? {
        val root = service.getActiveWindowRoot(display) ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }
    private fun appBounds(service: AccessibilityCoreService, display: Int, pkg: String): Rect {
        val root = requireNotNull(service.getActiveWindowRoot(display))
        return try {
            check(root.packageName?.toString() == pkg)
            Rect().also(root::getBoundsInScreen)
        } finally { root.recycle() }
    }
    private fun nodeBounds(service: AccessibilityCoreService, display: Int, pkg: String, description: String): Rect {
        val root = requireNotNull(service.getActiveWindowRoot(display))
        fun find(node: AccessibilityNodeInfo): Rect? {
            if (node.contentDescription?.toString() == description) return Rect().also(node::getBoundsInScreen)
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { find(child)?.let { return it } } finally { child.recycle() }
            }
            return null
        }
        return try { check(root.packageName?.toString() == pkg); requireNotNull(find(root)) }
        finally { root.recycle() }
    }
    private suspend fun awaitMarker(service: AccessibilityCoreService, display: Int, pkg: String, state: String): List<String> {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(display)
            if (root != null) try {
                if (root.packageName?.toString() == pkg) {
                    fun find(node: AccessibilityNodeInfo): String? {
                        node.contentDescription?.toString()?.takeIf { it.startsWith("visual-fixture:$state:") }?.let { return it }
                        for (index in 0 until node.childCount) {
                            val child = node.getChild(index) ?: continue
                            try { find(child)?.let { return it } } finally { child.recycle() }
                        }
                        return null
                    }
                    find(root)?.split(':')?.takeIf { it.size == 5 }?.let { return it }
                }
            } finally { root.recycle() }
            delay(100)
        }
        error("Fixture marker unavailable: $state")
    }
}
