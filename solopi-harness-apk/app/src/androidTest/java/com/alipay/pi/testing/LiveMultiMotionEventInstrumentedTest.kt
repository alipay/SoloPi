package com.alipay.pi.testing

import android.view.InputDevice
import android.view.MotionEvent
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveMultiMotionEventInstrumentedTest {
    @Test fun coalescedPinchReversalReachesDisposableSurface() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableMultiTouch") == "1")
        val marker = "reversal-${UUID.randomUUID()}"
        Log.i("LiveMultiTouchFixture", marker)
        instrumentation.targetContext.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity")
            .putExtra("verify_pinch_reversal", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync(); SystemClock.sleep(500)
        val at = SystemClock.uptimeMillis()
        fun event(action: LiveMultiPointerTracker.Action, index: Int, vararg points: LiveMultiPointerTracker.Pointer) =
            LiveMultiPointerTracker.Event(action, index, points.toList(), at, SystemClock.uptimeMillis())
        val coalescer = LiveMultiMoveCoalescer { event ->
            val touch = LiveMultiMotionEvent.obtain(event.action, event.actionIndex, event.pointers, at, SystemClock.uptimeMillis())
            try { instrumentation.uiAutomation.injectInputEvent(touch, true) } finally { touch.recycle(); SystemClock.sleep(80) }
        }
        val left = LiveMultiPointerTracker.Pointer(0, 0, 100, 200, 500)
        val right = LiveMultiPointerTracker.Pointer(1, 1, 200, 600, 500)
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, left)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, left, right)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, left.copy(x = 300), right.copy(x = 500))))
        val movedLeft = left.copy(x = 250); val movedRight = right.copy(x = 550)
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, movedLeft, movedRight)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_UP, 1, movedLeft, movedRight)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.UP, 0, movedLeft)))
        val descriptor = instrumentation.uiAutomation.executeShellCommand("logcat -d -s LiveMultiTouchFixture:I '*:S'")
        val log = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }.substringAfter(marker, "")
        assertTrue("test surface must observe both narrowing and widening", log.contains("pinch_reversal=true"))
    }

    @Test fun injectedTwoPointerGestureReachesDisposableTestSurface() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit disposable emulator is required", InstrumentationRegistry.getArguments().getString("disposableMultiTouch") == "1")
        val context = instrumentation.targetContext
        val marker = "gesture-${UUID.randomUUID()}"
        Log.i("LiveMultiTouchFixture", marker)
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync()
        SystemClock.sleep(500)
        val first = LiveMultiPointerTracker.Pointer(0, 0, 100, 200, 400)
        val second = LiveMultiPointerTracker.Pointer(1, 1, 200, 400, 400)
        val downAt = SystemClock.uptimeMillis()
        fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) {
            val event = LiveMultiMotionEvent.obtain(action, index, pointers, downAt, SystemClock.uptimeMillis())
            try { assertTrue("System rejected $action", instrumentation.uiAutomation.injectInputEvent(event, true)) }
            finally { event.recycle() }
            SystemClock.sleep(80)
        }
        var active = emptyList<LiveMultiPointerTracker.Pointer>()
        try {
            active = listOf(first); send(LiveMultiPointerTracker.Action.DOWN, 0, active)
            active = listOf(first, second); send(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, active)
            active = listOf(first.copy(x = 180), second.copy(x = 420))
            send(LiveMultiPointerTracker.Action.MOVE, 0, active)
            send(LiveMultiPointerTracker.Action.POINTER_UP, 0, active)
            active = listOf(second.copy(x = 420)); send(LiveMultiPointerTracker.Action.UP, 0, active)
            active = emptyList()
        } finally {
            if (active.isNotEmpty()) {
                val cancel = LiveMultiMotionEvent.obtain(LiveMultiPointerTracker.Action.CANCEL, 0, active, downAt, SystemClock.uptimeMillis())
                try { instrumentation.uiAutomation.injectInputEvent(cancel, true) } finally { cancel.recycle() }
            }
        }
        val descriptor = instrumentation.uiAutomation.executeShellCommand("logcat -d -s LiveMultiTouchFixture:I '*:S'")
        val log = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }.substringAfter(marker, "")
        assertTrue(log.contains("action=5 index=1 ids=0,1 down=$downAt"))
        assertTrue(log.contains("action=6 index=0 ids=0,1 down=$downAt"))
        assertTrue(log.contains("action=1 index=0 ids=1 down=$downAt"))
    }

    @Test fun pointerActionsKeepIdentityCoordinatesAndDownTime() {
        val first = LiveMultiPointerTracker.Pointer(0, 3, 100, 20, 40)
        val second = LiveMultiPointerTracker.Pointer(1, 7, 200, 60, 80)
        val events = listOf(
            LiveMultiMotionEvent.obtain(LiveMultiPointerTracker.Action.DOWN, 0, listOf(first), 100, 100),
            LiveMultiMotionEvent.obtain(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, listOf(first, second), 100, 110),
            LiveMultiMotionEvent.obtain(LiveMultiPointerTracker.Action.POINTER_UP, 0, listOf(first, second), 100, 120),
            LiveMultiMotionEvent.obtain(LiveMultiPointerTracker.Action.UP, 0, listOf(second), 100, 130)
        )
        try {
            assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP), events.map { it.actionMasked })
            assertEquals(1, events[1].actionIndex)
            assertEquals(0, events[2].actionIndex)
            assertEquals(2, events[1].pointerCount)
            assertEquals(0, events[1].getPointerId(0)); assertEquals(1, events[1].getPointerId(1))
            assertEquals(60f, events[1].getX(1), 0f); assertEquals(80f, events[1].getY(1), 0f)
            assertEquals(1, events[3].getPointerId(0))
            assertTrue(events.all { it.downTime == 100L && it.source == InputDevice.SOURCE_TOUCHSCREEN })
        } finally { events.forEach(MotionEvent::recycle) }
    }
}
