package com.alipay.pi.service.accessibility

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val READY = "static-frame-ready"
private const val TOUCHED = "static-frame-touched"

/** A single redraw on touch, with no cursor, keyboard or periodic invalidation. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class StaticFrameView(context: Context) : View(context) {
    private var touched = false
    private val paint = Paint().apply { color = Color.GREEN }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        if (touched) canvas.drawRect(100f, 400f, 400f, 700f, paint)
        else if (contentDescription == null) contentDescription = READY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !touched) {
            touched = true
            contentDescription = TOUCHED
            invalidate()
        }
        return true
    }
}

@RunWith(AndroidJUnit4::class)
class SecondaryStaticFrameInstrumentedTest {
    @Test fun frameDrawnDuringGestureRemainsAvailableAfterCallback() = runBlocking {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val waitMillis = args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000
        val deadline = SystemClock.uptimeMillis() + waitMillis
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance)
        val context = instrumentation.targetContext.applicationContext
        val adb = AdbManager(context)
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue(adb.connectionState.value is AdbConnectionState.Connected)
            val mainPackage = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
            val session = SecondaryDisplayManager(context, adb).start().getOrThrow()
            var launched = false
            var taskId = -1
            var primaryFailure: Throwable? = null
            try {
                assertEquals("A previous fixture task must not exist", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://static-frame"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals(0, session.startActivity(intent))
                taskId = session.fixtureTaskId()
                assertTrue("Fixture task identity unavailable", taskId >= 0)
                val readyDeadline = SystemClock.uptimeMillis() + 10_000
                while (activePackage(service, session.displayId) != instrumentation.context.packageName &&
                    SystemClock.uptimeMillis() < readyDeadline) SystemClock.sleep(100)
                assertEquals(instrumentation.context.packageName, activePackage(service, session.displayId))
                val bounds = requireNotNull(waitForBounds(service, session.displayId, READY)) { "Fixture did not finish its first draw" }
                assertTrue("Fixture is too small for the test point", bounds.width() > 400 && bounds.height() > 700)
                val touchX = bounds.left + 250
                val touchY = bounds.top + 550

                session.invalidateFrame()
                val startedNanos = System.nanoTime()
                val finishedNanos = AtomicLong()
                val completed = CountDownLatch(1)
                var succeeded = false
                GestureController().longClick(touchX, touchY, 1_000, { success ->
                    succeeded = success
                    finishedNanos.set(System.nanoTime())
                    completed.countDown()
                }, session.displayId)
                assertTrue("Gesture callback timed out", completed.await(5, TimeUnit.SECONDS))
                assertTrue("Gesture failed", succeeded)
                assertTrue("Gesture was not delivered to the fixture", waitForBounds(service, session.displayId, TOUCHED) != null)
                val frame = requireNotNull(session.snapshot()) { "No frame after the gesture began" }
                val generation = frame.generation
                try {
                    assertTrue("Fixture must draw before gesture completion", frame.timestampNanos in startedNanos..finishedNanos.get())
                    assertEquals("Touched frame was not captured", Color.GREEN, frame.bitmap.getPixel(touchX, touchY))
                } finally { frame.bitmap.recycle() }

                SystemClock.sleep(1_000)
                val still = requireNotNull(session.snapshot()) { "Static frame was discarded after the callback" }
                try {
                    assertEquals("Fixture did not become static", generation, still.generation)
                    assertEquals(Color.GREEN, still.bitmap.getPixel(touchX, touchY))
                    assertTrue("Cached frame must be newer than gesture start", still.timestampNanos >= startedNanos)
                } finally { still.bitmap.recycle() }
            } catch (failure: Throwable) {
                primaryFailure = failure
                throw failure
            } finally {
                val cleanupFailure = runCatching {
                    var observedTask = -2
                    var afterClose = -2
                    var backAccepted = false
                    try {
                        observedTask = session.fixtureTaskId()
                        backAccepted = taskId >= 0 && observedTask == taskId &&
                            session.fixtureKey(taskId, android.view.KeyEvent.KEYCODE_BACK)
                        val closeDeadline = SystemClock.uptimeMillis() + 5_000
                        while (launched && taskId >= 0 && session.fixtureTaskId() != -1 &&
                            SystemClock.uptimeMillis() < closeDeadline) SystemClock.sleep(100)
                        afterClose = session.fixtureTaskId()
                    } finally {
                        session.release()
                    }
                    val closed = !launched || (taskId >= 0 && afterClose == -1)
                    assertTrue("Fixture cleanup uncertain (expectedTask=$taskId, observedTask=$observedTask, backAccepted=$backAccepted, afterClose=$afterClose)", closed)
                    assertFalse(session.valid)
                    assertEquals("Primary display foreground changed", mainPackage, activePackage(service, Display.DEFAULT_DISPLAY))
                }.exceptionOrNull()
                if (cleanupFailure != null) {
                    if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure)
                    else throw cleanupFailure
                }
            }
        } finally { adb.disconnect() }
    }

    private fun activePackage(service: AccessibilityCoreService, displayId: Int): String? {
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    private fun waitForBounds(service: AccessibilityCoreService, displayId: Int, marker: String): Rect? {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(displayId)
            val bounds = try { root?.let { findBounds(it, marker) } } finally { root?.recycle() }
            if (bounds != null) return bounds
            SystemClock.sleep(100)
        }
        return null
    }

    private fun findBounds(node: AccessibilityNodeInfo, marker: String): Rect? {
        if (node.contentDescription?.toString() == marker) return Rect().also(node::getBoundsInScreen)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = try { findBounds(child, marker) } finally { child.recycle() }
            if (found != null) return found
        }
        return null
    }
}
