package com.alipay.pi.service.accessibility

import android.annotation.SuppressLint
import android.app.Activity
import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.skill.builtin.SecondaryWechatSendResult
import com.alipay.pi.skill.builtin.SecondaryWechatSendStage
import com.alipay.pi.skill.builtin.runSecondaryWechatSend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.resume

/** A signed test-only app, never WeChat. Marker is an independent fixture ground truth. */
@SuppressLint("ClickableViewAccessibility")
internal fun setSendTransactionFixtureContent(activity: Activity, mode: String) {
    if (!"delivered".equals(mode) && !"ignored".equals(mode) && !"old".equals(mode) && !"scroll".equals(mode)) {
        throw IllegalArgumentException("Unsupported fixture mode")
    }
    val root = FrameLayout(activity)
    root.setBackgroundColor(Color.WHITE)
    val marker = TextView(activity)
    marker.text = "TEST FIXTURE"
    marker.setTextColor(Color.BLACK)
    marker.textSize = 24f
    val markerParams = FrameLayout.LayoutParams(500, 80)
    markerParams.topMargin = 100
    markerParams.leftMargin = 40
    root.addView(marker, markerParams)
    val bubble = TextView(activity)
    bubble.text = "FIXTURE MESSAGE"
    bubble.textSize = 28f
    bubble.setTextColor(Color.BLACK)
    bubble.setBackgroundColor(Color.LTGRAY)
    bubble.visibility = if ("old".equals(mode)) View.VISIBLE else View.INVISIBLE
    val draft = TextView(activity)
    draft.text = "FIXTURE MESSAGE"
    draft.textSize = 28f
    draft.setTextColor(Color.BLACK)
    draft.setBackgroundColor(Color.YELLOW)
    val button = TextView(activity)
    button.text = "SEND"
    button.textSize = 24f
    button.setTextColor(Color.WHITE)
    button.setBackgroundColor(Color.BLUE)
    val bubbleParams = FrameLayout.LayoutParams(450, 100)
    bubbleParams.topMargin = 600
    bubbleParams.leftMargin = 500
    root.addView(bubble, bubbleParams)
    val draftParams = FrameLayout.LayoutParams(550, 100)
    draftParams.topMargin = 900
    draftParams.leftMargin = 40
    root.addView(draft, draftParams)
    val buttonParams = FrameLayout.LayoutParams(180, 100)
    buttonParams.topMargin = 900
    buttonParams.leftMargin = 650
    root.addView(button, buttonParams)
    val controller = SendFixtureController(mode, marker, bubble, draft, button)
    button.setOnTouchListener(controller)
    activity.setContentView(root)
    button.postDelayed(controller, 700)
}

/** Runs in the test APK's separate process, where the target app's Kotlin runtime is absent. */
private class SendFixtureController(
    private val mode: String,
    private val marker: TextView,
    private val bubble: TextView,
    private val draft: TextView,
    private val button: TextView,
) : View.OnTouchListener, Runnable {
    private var hits = 0

    override fun run() { updateMarker("ready") }

    private fun updateMarker(state: String) {
        val point = IntArray(2)
        button.getLocationOnScreen(point)
        marker.contentDescription = StringBuilder("send-fixture:").append(state).append(':')
            .append(point[0] + button.width / 2).append(':').append(point[1] + button.height / 2)
            .append(':').append(hits).toString()
    }

    override fun onTouch(view: View?, event: MotionEvent?): Boolean {
        if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            hits++
            if ("delivered".equals(mode)) {
                draft.visibility = View.INVISIBLE
                bubble.visibility = View.VISIBLE
                updateMarker("delivered")
            } else if ("scroll".equals(mode)) {
                draft.visibility = View.INVISIBLE
                bubble.visibility = View.VISIBLE
                updateMarker("scroll")
            } else if ("old".equals(mode)) updateMarker("old") else updateMarker("ignored")
        }
        return true
    }
}

/** Fixture confirmation checks the fixture's own marker. It does not invoke production WeChat OCR review. */
@RunWith(AndroidJUnit4::class)
class SecondarySendTransactionFixtureInstrumentedTest {
    @Test fun deliveredFixtureChangesBubbleAndDraft() = runBlocking { runFixture("delivered", true, true) }
    @Test fun unresponsiveFixtureIsUncertain() = runBlocking { runFixture("ignored", false, false) }
    @Test fun oldIdenticalMessageIsNotNewDelivery() = runBlocking { runFixture("old", false, false) }
    @Test fun scrolledOldMessageIsNotNewDelivery() = runBlocking { runFixture("scroll", false, true) }

    private suspend fun runFixture(mode: String, expectedConfirmed: Boolean, expectedPixelsChanged: Boolean) {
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
        val primaryBefore = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
        val adb = AdbManager(context)
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toIntOrNull() ?: AdbManager.DEFAULT_PORT)
            check(adb.connectionState.value is AdbConnectionState.Connected) { "Paired internal ADB unavailable" }
            val session = SecondaryDisplayManager(context, adb).start().getOrThrow()
            var taskId = -1
            var launched = false
            try {
                assertEquals("Existing fixture must not be disturbed", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://send-fixture/$mode"))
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
                val x = ready[2].toInt()
                val y = ready[3].toInt()
                assertEquals("0", ready[4])
                delay(1_000)
                val first = requireNotNull(service.takeTimedScreenshot(session.displayId)).bitmap
                var locked = false
                var dispatches = 0
                val stages = mutableListOf<SecondaryWechatSendStage>()
                try {
                    suspend fun attempt(): SecondaryWechatSendResult = runSecondaryWechatSend(
                        review = { session.fixtureTaskId() == taskId },
                        current = { session.fixtureTaskId() == taskId },
                        claim = { if (locked) false else { locked = true; true } },
                        dispatch = {
                            dispatches++
                            withTimeoutOrNull(5_000L) {
                                suspendCancellableCoroutine { continuation ->
                                    GestureController().click(x, y, { value -> if (continuation.isActive) continuation.resume(value) }, session.displayId)
                                }
                            } == true
                        },
                        confirm = { awaitMarker(service, session.displayId, fixturePackage, mode)[1] == "delivered" },
                        cleanup = {}, onStage = { stages += it },
                    )
                    val result = attempt()
                    assertEquals(if (expectedConfirmed) SecondaryWechatSendResult.CONFIRMED else SecondaryWechatSendResult.UNCERTAIN, result)
                    assertTrue("The fixture must receive the touch", SecondaryWechatSendStage.GESTURE_CALLBACK_COMPLETED in stages)
                    val observed = awaitMarker(service, session.displayId, fixturePackage, mode)
                    assertEquals("1", observed[4])
                    assertTrue(locked)
                    assertEquals(SecondaryWechatSendResult.ALREADY_ATTEMPTED, attempt())
                    assertEquals(1, dispatches)
                    assertEquals("1", awaitMarker(service, session.displayId, fixturePackage, mode)[4])
                    delay(1_000)
                    val second = requireNotNull(service.takeTimedScreenshot(session.displayId)).bitmap
                    try {
                        // The two static fixture screenshots expose actual bubble/draft pixels. The
                        // scrolled case changes pixels but the independent fixture marker rejects it.
                        assertEquals(expectedPixelsChanged, !first.sameAs(second))
                    } finally { second.recycle() }
                } finally { first.recycle() }
            } finally {
                var closed = !launched
                try {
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
                assertTrue("Fixture task cleanup not confirmed", closed)
                assertEquals("Primary display task not restored", primaryBefore, activePackage(service, Display.DEFAULT_DISPLAY))
            }
        } finally { adb.disconnect(); check(automation != null) }
    }

    private fun activePackage(service: AccessibilityCoreService, display: Int): String? {
        val root = service.getActiveWindowRoot(display) ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    private suspend fun awaitMarker(service: AccessibilityCoreService, display: Int, pkg: String, state: String): List<String> {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(display)
            if (root != null) try {
                if (root.packageName?.toString() == pkg) {
                    fun find(node: AccessibilityNodeInfo): String? {
                        node.contentDescription?.toString()?.takeIf { it.startsWith("send-fixture:$state:") }?.let { return it }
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
