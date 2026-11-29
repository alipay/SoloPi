package com.alipay.pi.service.agent

import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.SecondaryUnseenInputFixtureActivity
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.ui.chat.SecondaryReviewCoordinator
import com.alipay.pi.ui.chat.SecondaryReviewDetails
import com.alipay.pi.ui.chat.SecondaryReviewStage
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Fixed-fixture test; no external application or message is touched. */
@RunWith(AndroidJUnit4::class)
class SecondaryReviewOverlayInstrumentedTest {
    @Test fun reviewCanBeRejectedOrCancelledWithoutMovingFixtureFocus() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 30)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        assumeTrue("Overlay permission is required", AgentFloatingOverlay.hasPermission(context))
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val args = InstrumentationRegistry.getArguments()
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service must be connected" }
        val fixturePackage = instrumentation.context.packageName
        val primaryBefore = requireNotNull(focusedApp(service, Display.DEFAULT_DISPLAY)) { "Primary window unavailable" }
        val adb = AdbManager(context)
        val coordinator = SecondaryReviewCoordinator().also { it.start() }
        val overlay = AgentFloatingOverlay(context)
        val presentationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var presentation: Job? = null
        var failure: Throwable? = null
        var taskId = -1
        var launched = false
        val showResult = AtomicReference("not_requested")
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires paired internal ADB", adb.connectionState.value is AdbConnectionState.Connected)
            val session = SecondaryDisplayManager(context, adb).start(SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS).getOrThrow()
            try {
                assertEquals("Existing fixture must not be disturbed", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://static-frame"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals("Fixture launch failed", 0, session.startActivity(intent))
                val taskDeadline = SystemClock.uptimeMillis() + 10_000
                do {
                    taskId = session.fixtureTaskId()
                    if (taskId < 0) SystemClock.sleep(100)
                } while (taskId < 0 && SystemClock.uptimeMillis() < taskDeadline)
                assertTrue("Fixture task unavailable", taskId >= 0)
                val fixtureWindow = waitForFocusedApp(service, session.displayId, fixturePackage)
                assertEquals("Fixture did not receive global focus", fixtureWindow, activeWindowId(service))
                val frameDeadline = SystemClock.uptimeMillis() + 10_000
                var frame = session.snapshot()
                while (frame == null && SystemClock.uptimeMillis() < frameDeadline) {
                    SystemClock.sleep(100)
                    frame = session.snapshot()
                }
                val captured = requireNotNull(frame) { "Fixture frame unavailable" }
                val image = try {
                    ByteArrayOutputStream().use { out ->
                        assertTrue(captured.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                        out.toByteArray()
                    }
                } finally { captured.bitmap.recycle() }

                instrumentation.runOnMainSync {
                    overlay.show(MutableStateFlow(AgentState.THINKING), MutableStateFlow<Bitmap?>(null))
                    presentation = presentationScope.launch {
                        coordinator.request.collect { request ->
                            if (request == null) overlay.hideReview()
                            else {
                                val shown = overlay.showReview(request) { coordinator.respond(request.id, it) }
                                showResult.set("returned=$shown;${overlayAttachment(overlay)}")
                                instrumentation.sendStatus(0, Bundle().apply { putString("review_show", showResult.get()) })
                            }
                        }
                    }
                }
                val marker = "Fixture review 68129"
                val details = SecondaryReviewDetails(SecondaryReviewStage.BEFORE_INPUT, marker, "fixture text")
                val first = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(image, details, 60_000) }
                val reject = waitForReviewButton(overlay, marker, context.getString(com.alipay.pi.R.string.secondary_review_reject), showResult)
                assertNotNull("Review overlay or reject button is not visible", reject)
                assertTrue("Touch injection failed", injectPrimaryTap(automation, requireNotNull(reject)))
                assertFalse("Reject callback must not confirm", requireNotNull(withTimeout(5_000) { first.await() }).accepted)
                waitForNoReview(overlay)
                assertEquals("Overlay stole focus from the secondary fixture", fixtureWindow, activeWindowId(service))
                assertEquals("Fixture task changed", taskId, session.fixtureTaskId())

                val second = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(image, details, 60_000) }
                val visible = waitForReviewButton(overlay, marker, context.getString(com.alipay.pi.R.string.secondary_review_confirm), showResult)
                assertNotNull("Second review was not visible", visible)
                second.cancelAndJoin()
                waitForNoReview(overlay)
                assertEquals("Cancellation changed secondary focus", fixtureWindow, activeWindowId(service))
                assertEquals("Fixture task changed after cancellation", taskId, session.fixtureTaskId())
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                coordinator.stop()
                presentation?.cancel()
                presentationScope.cancel()
                instrumentation.runOnMainSync { overlay.hide() }
                var closed = !launched
                try {
                    repeat(4) {
                        val current = session.fixtureTaskId()
                        if (current == -1) closed = true
                        else if (!closed && current == taskId && taskId >= 0) {
                            session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                            SystemClock.sleep(500)
                        }
                    }
                    closed = closed || session.fixtureTaskId() == -1
                } finally { session.release() }
                var reviewRemains = true
                instrumentation.runOnMainSync { reviewRemains = reviewView(overlay)?.isAttachedToWindow == true }
                val cleanupError = when {
                    !closed -> AssertionError("Fixture cleanup not confirmed")
                    session.valid -> AssertionError("Secondary display was not released")
                    focusedApp(service, Display.DEFAULT_DISPLAY) != primaryBefore -> AssertionError("Primary window was not restored")
                    reviewRemains -> AssertionError("Review overlay remained after cleanup")
                    else -> null
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("review_fixture_cleanup", "closed=$closed;displayReleased=${!session.valid};primaryRestored=${focusedApp(service, Display.DEFAULT_DISPLAY) == primaryBefore}") })
                if (cleanupError != null) {
                    if (failure != null) failure.addSuppressed(cleanupError) else throw cleanupError
                }
            }
        } finally {
            coordinator.stop()
            presentationScope.cancel()
            adb.disconnect()
        }
    }

    private fun waitForFocusedApp(service: AccessibilityCoreService, displayId: Int, pkg: String): Int {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            val window = focusedApp(service, displayId)
            if (window?.second == pkg) return window.first
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Fixture window did not become focused")
    }

    private fun focusedApp(service: AccessibilityCoreService, displayId: Int): Pair<Int, String>? {
        val window = service.windowsOnAllDisplays[displayId].orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }.singleOrNull() ?: return null
        val root = window.root ?: return null
        return try { root.packageName?.toString()?.let { window.id to it } } finally { root.recycle() }
    }

    private fun activeWindowId(service: AccessibilityCoreService): Int? {
        val root = service.rootInActiveWindow ?: return null
        return try { root.windowId } finally { root.recycle() }
    }

    private fun waitForReviewButton(overlay: AgentFloatingOverlay, marker: String, label: String,
                                    showResult: AtomicReference<String>): Rect? {
        val deadline = SystemClock.uptimeMillis() + 25_000
        var nextReport = 0L
        do {
            var bounds: Rect? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                bounds = findReviewButtonBounds(overlay, marker, label)
            }
            bounds?.let { return it }
            if (SystemClock.uptimeMillis() >= nextReport) {
                var attachment = "unavailable"
                InstrumentationRegistry.getInstrumentation().runOnMainSync { attachment = overlayAttachment(overlay) }
                InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                    putString("review_wait", "show=${showResult.get()};current=$attachment")
                })
                nextReport = SystemClock.uptimeMillis() + 5_000
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return null
    }

    /** Inspect the existing private view from test code; no diagnostic API is shipped. */
    private fun overlayAttachment(overlay: AgentFloatingOverlay): String = runCatching {
        val view = reviewView(overlay)
        "view=${view != null};attached=${view?.isAttachedToWindow == true};visible=${view?.visibility == android.view.View.VISIBLE}"
    }.getOrElse { "inspection_failed=${it.javaClass.simpleName}" }

    private fun reviewView(overlay: AgentFloatingOverlay): View? {
        val field = AgentFloatingOverlay::class.java.getDeclaredField("reviewView").apply { isAccessible = true }
        return field.get(overlay) as? View
    }

    private fun waitForNoReview(overlay: AgentFloatingOverlay) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            var attached = true
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                attached = reviewView(overlay)?.isAttachedToWindow == true
            }
            if (!attached) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Review overlay was not removed")
    }

    private fun findReviewButtonBounds(overlay: AgentFloatingOverlay, marker: String, label: String): Rect? {
        val root = reviewView(overlay) ?: return null
        if (!root.isAttachedToWindow || !root.isShown || root.display?.displayId != Display.DEFAULT_DISPLAY) return null
        val all = mutableListOf<View>()
        fun visit(view: View) {
            all.add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
        if (all.none { it is TextView && it.isShown && it.text.toString().contains(marker) }) return null
        val button = all.filterIsInstance<Button>().filter { it.isShown && it.isEnabled && it.text.toString() == label }.singleOrNull()
            ?: return null
        val bounds = Rect()
        if (!button.getGlobalVisibleRect(bounds) || bounds.isEmpty) return null
        // getGlobalVisibleRect is relative to the root view, not the screen.
        val rootLocation = IntArray(2)
        root.rootView.getLocationOnScreen(rootLocation)
        bounds.offset(rootLocation[0], rootLocation[1])
        val displayBounds = Rect()
        root.getWindowVisibleDisplayFrame(displayBounds)
        if (displayBounds.isEmpty || !bounds.intersect(displayBounds) || bounds.isEmpty) return null
        return bounds
    }

    private fun injectPrimaryTap(automation: UiAutomation, bounds: Rect): Boolean {
        val downTime = SystemClock.uptimeMillis()
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        fun event(action: Int, at: Long): MotionEvent = MotionEvent.obtain(downTime, at, action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
            // setDisplayId is a test API and is intentionally resolved only by this instrumentation test.
            javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(this, Display.DEFAULT_DISPLAY)
        }
        val down = event(MotionEvent.ACTION_DOWN, downTime)
        val up = event(MotionEvent.ACTION_UP, downTime + 50)
        return try {
            if (!automation.injectInputEvent(down, true)) false
            else {
                SystemClock.sleep(50)
                automation.injectInputEvent(up, true)
            }
        } finally { down.recycle(); up.recycle() }
    }
}
