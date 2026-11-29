package com.alipay.pi.service.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Fixed fixture only; no input text or node content is observed. */
@RunWith(AndroidJUnit4::class)
class SecondaryIncludeViewsInstrumentedTest {
    @Test fun inspectHiddenFocusedFieldsWithoutStealingPrimaryFocus() = runBlocking {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service must be connected" }
        val originalFlag = service.serviceInfo.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS != 0
        val adb = AdbManager(instrumentation.targetContext.applicationContext)
        try {
            instrumentation.runOnMainSync {
                val info = service.serviceInfo
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                service.serviceInfo = info
            }
            assertTrue("Include views flag was not accepted", service.serviceInfo.flags and
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS != 0)
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires a paired internal ADB connection", adb.connectionState.value is AdbConnectionState.Connected)
            val primary = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
            for (fixture in listOf("retained-focus", "retained-focus-custom")) {
                val session = SecondaryDisplayManager(instrumentation.targetContext.applicationContext, adb).start().getOrThrow()
                var taskId = -1
                var launched = false
                var failure: Throwable? = null
                try {
                    assertEquals(-1, session.fixtureTaskId())
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://$fixture"))
                        .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                    launched = true
                    assertEquals(0, session.startActivity(intent))
                    taskId = session.fixtureTaskId()
                    assertTrue("Fixture task identity unavailable", taskId >= 0)
                    assertEquals("retained-focus-ready", waitMarker(service, session.displayId,
                        "retained-focus-ready", "retained-focus-request-failed"))
                    val root = requireNotNull(service.getActiveWindowRoot(session.displayId))
                    val bounds = try { Rect().also(root::getBoundsInScreen) } finally { root.recycle() }
                    val before = inspect(service, session.displayId, instrumentation.context.packageName, bounds)
                    val latch = CountDownLatch(1)
                    var delivered = false
                    GestureController().click(bounds.centerX(), bounds.top + 590, { ok -> delivered = ok; latch.countDown() }, session.displayId)
                    assertTrue("Touch did not complete", latch.await(10, TimeUnit.SECONDS) && delivered)
                    assertEquals("retained-focus-target-touched", waitMarker(service, session.displayId,
                        "retained-focus-target-touched", "retained-focus-not-retained"))
                    val after = inspect(service, session.displayId, instrumentation.context.packageName, bounds)
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("fixture", if (fixture == "retained-focus") "EDIT_TEXT" else "CUSTOM")
                        for ((key, value) in before) putBoolean("before_$key", value)
                        for ((key, value) in after) putBoolean("after_$key", value)
                    })
                    assertEquals("Fixture task changed", taskId, session.fixtureTaskId())
                } catch (t: Throwable) {
                    failure = t
                    throw t
                } finally {
                    var closed = !launched
                    try {
                        val current = session.fixtureTaskId()
                        if (current == -1) closed = true
                        else if (current == taskId && taskId >= 0) {
                            session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                            val until = SystemClock.uptimeMillis() + 5_000
                            while (session.fixtureTaskId() == taskId && SystemClock.uptimeMillis() < until) SystemClock.sleep(100)
                            closed = session.fixtureTaskId() == -1
                        }
                    } finally { session.release() }
                    if (failure == null) {
                        assertTrue("Fixture cleanup not confirmed", closed)
                        assertEquals("Primary display foreground changed", primary, activePackage(service, Display.DEFAULT_DISPLAY))
                    }
                }
            }
        } finally {
            adb.disconnect()
            instrumentation.runOnMainSync {
                val current = AccessibilityCoreService.instance
                if (current != null) {
                    val info = current.serviceInfo
                    info.flags = if (originalFlag) info.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    else info.flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv()
                    current.serviceInfo = info
                }
            }
        }
    }

    private fun inspect(service: AccessibilityCoreService, display: Int, expectedPackage: String, bounds: Rect): Map<String, Boolean> {
        val root = service.getActiveWindowRoot(display) ?: return mapOf("root" to false)
        try {
            val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return mapOf("root" to true, "focus" to false)
            try {
                val focusBounds = Rect().also(focus::getBoundsInScreen)
                return mapOf(
                    "root" to true, "focus" to true, "focused" to focus.isFocused,
                    "editable" to focus.isEditable, "password" to focus.isPassword,
                    "same_window" to (focus.windowId == root.windowId),
                    "same_package" to (focus.packageName?.toString() == expectedPackage),
                    "covers_a" to focusBounds.contains(bounds.centerX(), bounds.top + 590),
                    "covers_b" to focusBounds.contains(bounds.centerX(), bounds.top + 890),
                )
            } finally { focus.recycle() }
        } finally { root.recycle() }
    }

    private fun activePackage(service: AccessibilityCoreService, display: Int): String? {
        val root = service.getActiveWindowRoot(display) ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    private fun waitMarker(service: AccessibilityCoreService, display: Int, vararg markers: String): String {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(display)
            if (root != null) try {
                fun contains(node: AccessibilityNodeInfo, target: String): Boolean {
                    if (node.contentDescription?.toString() == target) return true
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        if (try { contains(child, target) } finally { child.recycle() }) return true
                    }
                    return false
                }
                markers.firstOrNull { contains(root, it) }?.let { return it }
            } finally { root.recycle() }
            SystemClock.sleep(100)
        }
        error("Fixture marker unavailable")
    }
}
