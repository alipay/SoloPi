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
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.data.repository.ToolScreenshotBudgeter
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val TARGET_READY = "crop-target-ready"
private const val TARGET_HIT = "crop-target-hit"
private const val TARGET_MISS = "crop-target-miss"

/** A small test-only target records whether the injected point reached it. */
@SuppressLint("ClickableViewAccessibility")
internal fun setCropTargetFixtureContent(activity: Activity) {
    val marker = TextView(activity)
    marker.text = "crop-target-starting"
    marker.contentDescription = marker.text
    marker.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    val root = FrameLayout(activity)
    root.setBackgroundColor(Color.WHITE)
    root.setOnTouchListener(object : View.OnTouchListener {
        override fun onTouch(view: View?, event: MotionEvent?): Boolean {
            if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) setCropMarker(marker, TARGET_MISS)
            return true
        }
    })
    val markerParams = FrameLayout.LayoutParams(500, 100)
    markerParams.topMargin = 200
    root.addView(marker, markerParams)
    val target = View(activity)
    target.setBackgroundColor(Color.RED)
    target.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    target.setOnTouchListener(object : View.OnTouchListener {
        override fun onTouch(view: View?, event: MotionEvent?): Boolean {
            if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) setCropMarker(marker, TARGET_HIT)
            return true
        }
    })
    val targetParams = FrameLayout.LayoutParams(48, 48)
    targetParams.leftMargin = 650
    targetParams.topMargin = 950
    root.addView(target, targetParams)
    activity.setContentView(root)
    target.postDelayed(CropFixtureReady(target, marker), 1_000)
}

private fun setCropMarker(marker: TextView, value: String) {
    marker.text = value
    marker.contentDescription = value
}

private class CropFixtureReady(private val target: View, private val marker: TextView) : Runnable {
    override fun run() {
        val location = IntArray(2)
        target.getLocationOnScreen(location)
        setCropMarker(marker, "$TARGET_READY:${location[0]},${location[1]},${target.width},${target.height}")
    }
}

@RunWith(AndroidJUnit4::class)
class SecondaryCropClickInstrumentedTest {
    @Test fun compressedCropMapsToSmallFixtureTargetAndReleasesDisplay() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val fixturePackage = instrumentation.context.packageName
        require(fixturePackage == "${context.packageName}.test")
        require(context.packageManager.checkSignatures(context.packageName, fixturePackage) == PackageManager.SIGNATURE_MATCH)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val args = InstrumentationRegistry.getArguments()
        val focusMode = args.getString("secondaryFocusMode")?.let { requested ->
            requireNotNull(SecondaryDisplayFocusMode.entries.firstOrNull { it.name == requested }) {
                "secondaryFocusMode must be ISOLATED or ALLOW_TOP_FOCUS"
            }
        } ?: SecondaryDisplayFocusMode.ISOLATED
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service must be connected" }
        val primaryBefore = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
        val adb = AdbManager(context)
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires paired internal ADB", adb.connectionState.value is AdbConnectionState.Connected)
            val session = SecondaryDisplayManager(context, adb).start(focusMode).getOrThrow()
            val control = DisplayControlContext { Result.success(session) }
            var launched = false
            var taskId = -1
            var failure: Throwable? = null
            try {
                assertEquals("Existing fixture must not be disturbed", -1, session.fixtureTaskId())
                assertEquals(session.displayId, control.displayId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://crop-target"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals("Fixture launch failed", 0, control.startActivity(intent))
                val taskDeadline = SystemClock.uptimeMillis() + 10_000
                do {
                    taskId = session.fixtureTaskId()
                    if (taskId < 0) SystemClock.sleep(100)
                } while (taskId < 0 && SystemClock.uptimeMillis() < taskDeadline)
                assertTrue("Fixture task unavailable", taskId >= 0)
                val target = requireNotNull(waitForTargetBounds(service, session.displayId, fixturePackage)) {
                    "Fixture did not expose its ready marker and target geometry; " +
                        "focusMode=${focusMode.name}, " + windowDiagnostics(service, session.displayId, fixturePackage)
                }
                assertEquals(48, target.width())
                assertEquals(48, target.height())
                // A tall, offset crop exceeds the budgeter's 1280px limit after the initial screenshot resize.
                val region = Rect(target.left - 450, target.top - 850, target.right + 300, target.bottom + 850)
                assertTrue(region.left >= 0 && region.top >= 0)
                val skill = PhoneAutomationSkill(context)
                val screenshot = withContext(control) {
                    skill.execute(ToolCall("crop-screenshot", "phone_screenshot", JsonObject().apply {
                        add("region", JsonObject().apply {
                            addProperty("left", region.left); addProperty("top", region.top)
                            addProperty("right", region.right); addProperty("bottom", region.bottom)
                        })
                    }))
                }
                assertFalse("Crop screenshot failed: ${screenshot.content.take(250)}", screenshot.isError)
                val screenshotJson = JsonParser.parseString(screenshot.content).asJsonObject
                assertTrue("Crop screenshot not successful", screenshotJson.get("success").asBoolean)
                val image = screenshotJson.get("message").asString
                val originalWidth = screenshotJson.get("image_width").asInt
                val originalHeight = screenshotJson.get("image_height").asInt
                screenshotJson.addProperty("message", "[screenshot]")
                val prepared = withContext(control) {
                    ToolScreenshotBudgeter(context).prepare(listOf(
                        ChatMessage("user", "Inspect the target"),
                        ChatMessage("tool", "[phone_screenshot] $screenshotJson", toolCallId = "crop-screenshot",
                            toolName = "phone_screenshot", attachments = listOf(MessageAttachment("image", "", "image/png", base64 = image)))
                    ), 131_072)
                }
                val sent = JsonParser.parseString(prepared.last().content.removePrefix("[phone_screenshot] ")).asJsonObject
                val width = sent.get("image_width").asInt
                val height = sent.get("image_height").asInt
                assertTrue("Budgeted crop must actually shrink in both dimensions: " +
                    "${originalWidth}x$originalHeight -> ${width}x$height",
                    width < originalWidth && height < originalHeight)
                val click = JsonObject().apply {
                    listOf("crop_id", "crop_left", "crop_top", "crop_right", "crop_bottom",
                        "image_width", "image_height", "screen_width", "screen_height").forEach { add(it, sent.get(it)) }
                    addProperty("x", ((target.centerX() - region.left).toLong() * width / region.width()).toInt())
                    addProperty("y", ((target.centerY() - region.top).toLong() * height / region.height()).toInt())
                }
                val result = withContext(control) { skill.execute(ToolCall("crop-click", "phone_click", click)) }
                assertFalse("Crop click failed: ${result.content}", result.isError)
                assertTrue("Target did not receive the click", waitForMarker(service, session.displayId, fixturePackage, TARGET_HIT))
                assertFalse("Click reached fixture background", waitForMarker(service, session.displayId, fixturePackage, TARGET_MISS, 500))
                val repeated = withContext(control) { skill.execute(ToolCall("stale-crop", "phone_click", click)) }
                assertTrue("A crop cannot be reused after a click", repeated.isError)
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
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
                } finally { control.close() }
                val cleanup = runCatching {
                    assertTrue("Fixture cleanup not confirmed", closed)
                    assertFalse("Secondary display remained active", session.valid)
                    assertEquals("Primary foreground changed", primaryBefore, activePackage(service, Display.DEFAULT_DISPLAY))
                }.exceptionOrNull()
                if (cleanup != null) {
                    if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
                }
            }
        } finally {
            adb.disconnect()
            // Keep the automation object alive until all fixture cleanup is complete.
            assertNotNull(automation)
        }
    }

    private fun activePackage(service: AccessibilityCoreService, displayId: Int): String? {
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try { root.packageName?.toString() } finally { @Suppress("DEPRECATION") root.recycle() }
    }

    private fun findDescription(service: AccessibilityCoreService, displayId: Int, packageName: String,
                                predicate: (String) -> Boolean): String? {
        fun find(node: AccessibilityNodeInfo): String? {
            node.contentDescription?.toString()?.let { if (predicate(it)) return it }
            node.text?.toString()?.let { if (predicate(it)) return it }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                val result = try { find(child) } finally { @Suppress("DEPRECATION") child.recycle() }
                if (result != null) return result
            }
            return null
        }
        for (window in service.windowsOnAllDisplays[displayId].orEmpty()) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            try {
                if (root.packageName?.toString() == packageName) find(root)?.let { return it }
            } finally { @Suppress("DEPRECATION") root.recycle() }
        }
        return null
    }

    private fun windowDiagnostics(service: AccessibilityCoreService, displayId: Int, packageName: String): String {
        val windows = service.windowsOnAllDisplays[displayId].orEmpty()
        var apps = 0
        var roots = 0
        var fixtureRoots = 0
        var fixtureNodes = 0
        var startingMarkers = 0
        fun inspect(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || fixtureNodes >= 1_500) return
            fixtureNodes++
            if (node.contentDescription?.toString() == "crop-target-starting" ||
                node.text?.toString() == "crop-target-starting") startingMarkers++
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { inspect(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
            }
        }
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            apps++
            val root = window.root ?: continue
            try {
                roots++
                if (root.packageName?.toString() == packageName) {
                    fixtureRoots++
                    inspect(root, 0)
                }
            } finally { @Suppress("DEPRECATION") root.recycle() }
        }
        return "windows=${windows.size}, apps=$apps, roots=$roots, fixtureRoots=$fixtureRoots, " +
            "fixtureNodes=$fixtureNodes, startingMarkers=$startingMarkers"
    }

    private fun waitForTargetBounds(service: AccessibilityCoreService, displayId: Int, packageName: String): Rect? {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            val marker = findDescription(service, displayId, packageName) { it.startsWith("$TARGET_READY:") }
            val values = marker?.substringAfter(':')?.split(',')?.map { it.toIntOrNull() }
            if (values?.size == 4 && values.all { it != null }) {
                val (left, top, width, height) = values.map { requireNotNull(it) }
                if (width > 0 && height > 0) return Rect(left, top, left + width, top + height)
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return null
    }

    private fun waitForMarker(service: AccessibilityCoreService, displayId: Int, packageName: String,
                              description: String, timeoutMillis: Long = 10_000): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        do {
            if (findDescription(service, displayId, packageName) { it == description } != null) return true
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }
}
