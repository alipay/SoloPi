package com.alipay.pi.service.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Fixed-fixture diagnostic: it must never inspect or alter another app's input. */
@RunWith(AndroidJUnit4::class)
class SecondaryAccessibilityImeInstrumentedTest {
    @Test fun reportFixedFixtureConnectionAndReadback() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val fixturePackage = "${context.packageName}.test"
        require(instrumentation.context.packageName == fixturePackage)
        require(context.packageManager.checkSignatures(context.packageName, fixturePackage) == PackageManager.SIGNATURE_MATCH)
        @Suppress("DEPRECATION")
        val runner = context.packageManager.getInstrumentationInfo(
            ComponentName(fixturePackage, "androidx.test.runner.AndroidJUnitRunner"), 0)
        require(runner.targetPackage == context.packageName)

        val args = InstrumentationRegistry.getArguments()
        val focusMode = args.getString("secondaryFocusMode")?.let {
            requireNotNull(SecondaryDisplayFocusMode.entries.firstOrNull { mode -> mode.name == it }) {
                "secondaryFocusMode must be ISOLATED or ALLOW_TOP_FOCUS"
            }
        } ?: SecondaryDisplayFocusMode.ISOLATED
        instrumentation.sendStatus(0, Bundle().apply { putString("secondary_focus_mode", focusMode.name) })
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance)
        val oldInfo = requireNotNull(service.serviceInfo)
        val oldImeFlag = oldInfo.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0
        val previousKeyboard = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val primaryBefore = requireNotNull(primaryWindow(service))
        val adb = AdbManager(context)
        var flagChanged = false
        try {
            instrumentation.runOnMainSync {
                val info = requireNotNull(service.serviceInfo)
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                service.serviceInfo = info
                flagChanged = true
            }
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires paired internal ADB", adb.connectionState.value is AdbConnectionState.Connected)
            val session = SecondaryDisplayManager(context, adb).start(focusMode).getOrThrow()
            var taskId = -1
            var failure: Throwable? = null
            var closed = false
            try {
                assertEquals("Existing fixture task", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://ime-target"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                assertEquals("Fixture launch failed", 0, session.startActivity(intent))
                val taskDeadline = SystemClock.uptimeMillis() + 10_000
                do {
                    taskId = session.fixtureTaskId()
                    if (taskId < 0) SystemClock.sleep(100)
                } while (taskId < 0 && SystemClock.uptimeMillis() < taskDeadline)
                assertTrue("Fixture task unavailable", taskId >= 0)
                val bounds = awaitFixtureBounds(service, session.displayId, fixturePackage)
                val latch = CountDownLatch(1)
                var accepted = false
                GestureController().click(bounds.centerX(), bounds.top + 590, {
                    accepted = it
                    latch.countDown()
                }, session.displayId)
                assertTrue("Touch dispatch timed out", latch.await(10, TimeUnit.SECONDS))
                assertTrue("Touch dispatch rejected", accepted)
                val marker = awaitMarker(service, session.displayId, fixturePackage)
                assertTrue("Fixture did not receive touch: $marker", marker.contains("touched;focused=true;windowFocused=true;"))

                val inputDeadline = SystemClock.uptimeMillis() + 5_000
                while (service.inputMethod?.currentInputEditorInfo?.packageName != fixturePackage &&
                    SystemClock.uptimeMillis() < inputDeadline) SystemClock.sleep(100)
                var input: android.accessibilityservice.InputMethod? = null
                var editor: android.view.inputmethod.EditorInfo? = null
                var connection: android.accessibilityservice.InputMethod.AccessibilityInputConnection? = null
                instrumentation.runOnMainSync {
                    input = service.inputMethod
                    editor = input?.currentInputEditorInfo
                    if (editor?.packageName == fixturePackage && isPlainText(editor!!.inputType)) {
                        connection = input?.currentInputConnection
                    }
                }
                val capturedEditor = editor
                val capturedInput = input
                val eligible = capturedEditor?.packageName == fixturePackage && isPlainText(capturedEditor.inputType) &&
                    connection != null && session.fixtureTaskId() == taskId &&
                    fixtureWindow(service, session.displayId, fixturePackage) &&
                    globalActiveOnDisplay(service, session.displayId)
                if (eligible) instrumentation.runOnMainSync {
                    val first = capturedInput?.currentInputConnection
                    val second = capturedInput?.currentInputConnection
                    assertTrue("Android supplies a connection wrapper per access", first != null && second != null && first !== second)
                }
                var readback = "not_attempted"
                val fixtureConnection = connection
                if (eligible && fixtureConnection != null) {
                    // Inspect only the known empty fixture, after checking its task and current editor.
                    val before = fixtureConnection.getSurroundingText(100, 100, 0)?.text?.toString()
                    if (before == "" && capturedInput?.currentInputEditorInfo?.packageName == fixturePackage &&
                        session.fixtureTaskId() == taskId && fixtureWindow(service, session.displayId, fixturePackage) &&
                        globalActiveOnDisplay(service, session.displayId)) {
                        fixtureConnection.commitText("fixture input", 1, null)
                        val end = SystemClock.uptimeMillis() + 3_000
                        do {
                            if (capturedInput?.currentInputEditorInfo?.packageName != fixturePackage ||
                                session.fixtureTaskId() != taskId || !globalActiveOnDisplay(service, session.displayId)) break
                            if (fixtureConnection.getSurroundingText(100, 100, 0)?.text?.toString() == "fixture input") {
                                readback = "matched"
                                break
                            }
                            SystemClock.sleep(100)
                        } while (SystemClock.uptimeMillis() < end)
                        if (readback != "matched") readback = "unconfirmed"
                    } else readback = "precondition_unavailable"
                }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("fixture_accessibility_ime", "started=${capturedInput?.currentInputStarted == true};" +
                        "fixtureEditor=${capturedEditor?.packageName == fixturePackage};connection=${connection != null};" +
                        "eligible=$eligible;readback=$readback;primaryUnchanged=${primaryWindow(service) == primaryBefore}")
                })
                if (eligible) assertEquals("Fixed fixture input could not be read back", "matched", readback)
                assertEquals("Default input method changed", previousKeyboard,
                    Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                try {
                    repeat(4) {
                        val current = session.fixtureTaskId()
                        if (current == -1) closed = true
                        else if (current == taskId && taskId >= 0) {
                            session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                            SystemClock.sleep(500)
                        }
                    }
                    closed = closed || session.fixtureTaskId() == -1
                } finally { session.release() }
                val cleanupError = when {
                    !closed -> AssertionError("Fixture task cleanup not confirmed")
                    primaryWindow(service) != primaryBefore -> AssertionError("Primary window not restored")
                    else -> null
                }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("fixture_accessibility_ime_cleanup", "closed=$closed;primaryRestored=${primaryWindow(service) == primaryBefore}")
                })
                if (cleanupError != null) {
                    if (failure != null) failure.addSuppressed(cleanupError) else throw cleanupError
                }
            }
        } finally {
            adb.disconnect()
            if (flagChanged) instrumentation.runOnMainSync {
                val current = service.serviceInfo
                if (current != null) {
                    current.flags = if (oldImeFlag) current.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                        else current.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR.inv()
                    service.serviceInfo = current
                }
            }
        }
    }

    private fun isPlainText(type: Int): Boolean {
        val variation = type and InputType.TYPE_MASK_VARIATION
        return type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && variation !in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
    }

    private fun fixtureWindow(service: AccessibilityCoreService, display: Int, pkg: String): Boolean {
        val windows = service.windowsOnAllDisplays[display].orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        if (windows.size != 1 || !windows.single().isFocused) return false
        val root = windows.single().root ?: return false
        return try { root.packageName?.toString() == pkg && root.windowId == windows.single().id } finally { root.recycle() }
    }

    private fun globalActiveOnDisplay(service: AccessibilityCoreService, display: Int): Boolean {
        val root = service.rootInActiveWindow ?: return false
        val id = try { root.windowId } finally { root.recycle() }
        return service.windowsOnAllDisplays[display].orEmpty().any { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.id == id }
    }

    private fun primaryWindow(service: AccessibilityCoreService): Pair<Int, String>? {
        val window = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY].orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }.singleOrNull() ?: return null
        val root = window.root ?: return null
        return try { root.packageName?.toString()?.let { window.id to it } } finally { root.recycle() }
    }

    private fun awaitFixtureBounds(service: AccessibilityCoreService, display: Int, pkg: String): Rect {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(display)
            if (root != null) try {
                val bounds = Rect().also(root::getBoundsInScreen)
                if (root.packageName?.toString() == pkg && !bounds.isEmpty && bounds.height() > 1_000) return bounds
            } finally { root.recycle() }
            SystemClock.sleep(100)
        }
        error("Fixture bounds unavailable")
    }

    private fun awaitMarker(service: AccessibilityCoreService, display: Int, pkg: String): String {
        fun find(node: android.view.accessibility.AccessibilityNodeInfo): String? {
            val desc = node.contentDescription?.toString()
            if (desc?.startsWith("ime-target:touched;") == true) return desc
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val result = try { find(child) } finally { child.recycle() }
                if (result != null) return result
            }
            return null
        }
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(display)
            if (root != null) try {
                if (root.packageName?.toString() == pkg) find(root)?.let { return it }
            } finally { root.recycle() }
            SystemClock.sleep(100)
        }
        error("Fixture touch was not observed")
    }
}
