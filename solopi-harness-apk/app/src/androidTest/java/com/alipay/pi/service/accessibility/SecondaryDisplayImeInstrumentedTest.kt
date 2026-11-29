package com.alipay.pi.service.accessibility

import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.accessibility.AccessibilityWindowInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayManager
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val IME_FIXTURE_PREFIX = "ime-target:"

internal fun setImeTargetFixtureContent(activity: Activity) {
    val layout = FrameLayout(activity)
    val marker = TextView(activity)
    marker.text = "Input method fixture"
    marker.contentDescription = "ime-target:ready"
    val markerParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)
    markerParams.topMargin = 200
    layout.addView(marker, markerParams)
    val field = object : EditText(activity) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val handled = super.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                post(ImeTargetStatus(activity, this, marker))
            }
            return handled
        }
    }
    field.hint = "Input method target"
    field.isSingleLine = true
    val fieldParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
    fieldParams.topMargin = 500
    layout.addView(field, fieldParams)
    activity.setContentView(layout)
}

private class ImeTargetStatus(
    private val activity: Activity,
    private val field: EditText,
    private val marker: TextView,
) : Runnable {
    override fun run() {
        val imm = activity.getSystemService(InputMethodManager::class.java)
        val focused = field.hasFocus()
        val windowFocused = field.hasWindowFocus()
        val accepted = imm != null && imm.showSoftInput(field, 0)
        val active = imm != null && imm.isActive(field)
        marker.contentDescription = "ime-target:touched;focused=$focused;" +
            "windowFocused=$windowFocused;showAccepted=$accepted;active=$active"
    }
}

@RunWith(AndroidJUnit4::class)
class SecondaryDisplayImeInstrumentedTest {
    @Test fun inputMethodAppearsOnSecondaryDisplayWithoutChangingPrimary() = runBlocking { runImeTest(false) }

    @Test fun focusedFixtureProbeReportsActualFocusAndIme() = runBlocking { runImeTest(true) }

    private suspend fun runImeTest(probeFocus: Boolean) {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service must be connected" }
        val context = instrumentation.targetContext.applicationContext
        val adb = AdbManager(context)
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires a paired internal ADB connection", adb.connectionState.value is AdbConnectionState.Connected)
            val primaryPackage = requireNotNull(primaryFocusedPackage(service)) { "Focused primary application window unavailable" }
            val primaryIme = hasImeWindow(service, Display.DEFAULT_DISPLAY)
            val session = SecondaryDisplayManager(context, adb).start().getOrThrow()
            var taskId = -1
            var launched = false
            var failure: Throwable? = null
            var marker: String? = null
            var closed = false
            try {
                assertEquals("An existing fixture task must not be disturbed", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://ime-target"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals("Fixture must start on secondary display", 0, session.startActivity(intent))
                taskId = session.fixtureTaskId()
                assertTrue("Fixture task identity unavailable", taskId >= 0)
                if (probeFocus) {
                    val accepted = session.focusFixtureTask()
                    instrumentation.sendStatus(0, Bundle().apply { putBoolean("fixture_focus_accepted", accepted) })
                    assertTrue("Fixed fixture focus request was rejected", accepted)
                }

                val rootDeadline = SystemClock.uptimeMillis() + 10_000
                var bounds = Rect()
                while (bounds.isEmpty && SystemClock.uptimeMillis() < rootDeadline) {
                    val root = service.getActiveWindowRoot(session.displayId)
                    if (root != null) {
                        bounds = try { Rect().also(root::getBoundsInScreen) } finally { root.recycle() }
                    }
                    if (bounds.isEmpty) SystemClock.sleep(100)
                }
                assertTrue("Fixture bounds are unavailable: $bounds", !bounds.isEmpty && bounds.height() > 1_000)
                val clicked = CountDownLatch(1)
                var accepted = false
                GestureController().click(bounds.centerX(), bounds.top + 590, {
                    accepted = it
                    clicked.countDown()
                }, session.displayId)
                assertTrue("Fixture touch timed out", clicked.await(10, TimeUnit.SECONDS))
                assertTrue("Fixture touch was rejected", accepted)
                val markerDeadline = SystemClock.uptimeMillis() + 10_000
                while (SystemClock.uptimeMillis() < markerDeadline) {
                    marker = fixtureMarker(service, session.displayId)
                    if (marker?.startsWith("${IME_FIXTURE_PREFIX}touched;") == true) break
                    SystemClock.sleep(100)
                }
                instrumentation.sendStatus(0, Bundle().apply { putString("ime_fixture_marker", marker ?: "unavailable") })
                assertTrue("Target did not receive touch: $marker", marker?.startsWith("${IME_FIXTURE_PREFIX}touched;") == true)
                assertTrue("Target did not receive input focus: $marker", marker?.contains(";focused=true;") == true)
                assertTrue("Target window lacks focus: $marker", marker?.contains(";windowFocused=true;") == true)
                assertTrue("Input method show request was rejected: $marker", marker?.contains(";showAccepted=true;") == true)

                val until = SystemClock.uptimeMillis() + 15_000
                var secondaryIme = false
                while (SystemClock.uptimeMillis() < until && !secondaryIme) {
                    secondaryIme = hasImeWindow(service, session.displayId)
                    if (!secondaryIme) SystemClock.sleep(100)
                }
                assertEquals("Fixture task changed", taskId, session.fixtureTaskId())
                val primaryDuring = primaryFocusedPackage(service)
                val globalRoot = service.rootInActiveWindow
                val globalWindowId = try { globalRoot?.windowId } finally { globalRoot?.recycle() }
                val globalOnFixture = globalWindowId != null && service.windowsOnAllDisplays[session.displayId]
                    .orEmpty().any { it.id == globalWindowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("fixture_focus_observation", "secondaryIme=$secondaryIme;primaryFocused=$primaryDuring;globalActiveOnFixture=$globalOnFixture;primaryIme=${hasImeWindow(service, Display.DEFAULT_DISPLAY)}")
                })
                if (!probeFocus) {
                    assertTrue("A visible input method window was not observed on the secondary display", secondaryIme)
                    assertEquals("Primary foreground changed while input method was visible", primaryPackage, primaryDuring)
                    assertEquals("Primary input method visibility changed", primaryIme, hasImeWindow(service, Display.DEFAULT_DISPLAY))
                }
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                closed = !launched
                try {
                    repeat(3) {
                        val current = session.fixtureTaskId()
                        if (current == -1) closed = true
                        else if (current == taskId && taskId >= 0) {
                            session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                            SystemClock.sleep(500)
                            closed = session.fixtureTaskId() == -1
                        }
                    }
                } catch (t: Throwable) {
                    if (failure == null) failure = t else failure?.addSuppressed(t)
                } finally {
                    try { session.release() } catch (t: Throwable) {
                        if (failure == null) failure = t else failure?.addSuppressed(t)
                    }
                }
                val afterPackage = runCatching { primaryFocusedPackage(service) }.getOrNull()
                val afterIme = runCatching { hasImeWindow(service, Display.DEFAULT_DISPLAY) }.getOrNull()
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("ime_fixture_cleanup", "closed=$closed;primaryPackageUnchanged=${afterPackage == primaryPackage};primaryImeUnchanged=${afterIme == primaryIme}")
                    putString("ime_fixture_marker", marker ?: "unavailable")
                })
                val cleanupFailure = when {
                    !closed -> AssertionError("Fixture cleanup not confirmed")
                    afterPackage != primaryPackage -> AssertionError("Primary foreground changed after release")
                    afterIme != primaryIme -> AssertionError("Primary input method visibility changed after release")
                    else -> null
                }
                if (failure != null && cleanupFailure != null) failure?.addSuppressed(cleanupFailure)
                else if (failure == null && cleanupFailure != null) throw cleanupFailure
                if (failure != null) throw failure!!
            }
        } finally {
            adb.disconnect()
        }
    }

    private fun fixtureMarker(service: AccessibilityCoreService, displayId: Int): String? {
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try { findMarker(root) } finally { root.recycle() }
    }

    private fun findMarker(node: AccessibilityNodeInfo): String? {
        val text = node.contentDescription?.toString()
        if (text?.startsWith(IME_FIXTURE_PREFIX) == true) return text
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = try { findMarker(child) } finally { child.recycle() }
            if (found != null) return found
        }
        return null
    }

    private fun hasImeWindow(service: AccessibilityCoreService, displayId: Int): Boolean =
        service.windowsOnAllDisplays[displayId].orEmpty().any { window ->
            window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && !Rect().also(window::getBoundsInScreen).isEmpty
        }

    private fun primaryFocusedPackage(service: AccessibilityCoreService): String? {
        val window = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY].orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
            .singleOrNull() ?: return null
        val root = window.root ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }
}
