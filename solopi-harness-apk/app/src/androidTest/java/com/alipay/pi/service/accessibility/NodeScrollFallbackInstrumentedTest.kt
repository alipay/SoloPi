package com.alipay.pi.service.accessibility

import android.content.Context
import android.content.Intent
import android.app.UiAutomation
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises real node lookup and ADB fallback on an explicitly provisioned emulator. */
@RunWith(AndroidJUnit4::class)
class NodeScrollFallbackInstrumentedTest {
    @Test fun legacyVariableNodeScrollReplaysWithLocalAdb() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("localAdbPort")?.toIntOrNull()
        assumeTrue(args.getString("disposableVariableScroll") == "1" && port != null && port in 1..65535)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as com.alipay.pi.QwenPawApplication
        val dependencies = dagger.hilt.android.EntryPointAccessors.fromApplication(app, com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java)
        val source = """{"caseName":"variable scroll","operationLog":{"steps":[
            {"stepId":"set","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"position","allocValue":"0.5,0.75","allocType":"1"}}},
            {"stepId":"scroll","operationMethod":{"actionEnum":"SCROLL_TO_TOP","encrypt":false,"operationParam":{"text":"75","localClickPos":"${'$'}{position}"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.ScrollView","resourceId":"android:id/list","description":"scroll-fixture"}}
        ]}}"""
        val converted = com.alipay.pi.testing.SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        var caseId: String? = null
        var runId: String? = null
        suspend fun firstVisible(): Boolean {
            val tree = JsonParser.parseString(AdbFallbackExecutor(app.adbManager, app).getUiTree()).asJsonObject
            assertTrue(tree.toString(), tree.get("success").asBoolean)
            return tree.get("message").asString.contains("Scroll item 0")
        }
        try {
            kotlinx.coroutines.withTimeout(15_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", port!!)
                    if (!app.adbManager.isLocalConnected) delay(250)
                }
            }
            launch(app)
            assertTrue(firstVisible())
            caseId = dependencies.tests().saveCase("variable scroll fixture", "", converted.cases.single().steps, "com.alipay.pi.test")
            runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false,
                options = com.alipay.pi.testing.ReplayOptions(restartApp = false))
            val report = dependencies.tests().getReportsByRun(runId).single()
            assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            assertFalse("The parameterized scroll should move the target", firstVisible())
        } finally {
            runId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
            app.adbManager.disconnect()
        }
    }
    @Test fun nodeClickRejectedFallsBackButInterruptedDoesNot() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableNodeClick") == "1" && port != null && port in 1..65535)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val adb = AdbManager(context)
        suspend fun open() {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("node_click_rejection_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            assertTrue(visible("node-taps:0"))
        }
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isLocalConnected)
            adb.executeShell("settings delete secure enabled_accessibility_services")
            adb.executeShell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            adb.executeShell("settings put secure accessibility_enabled 1")
            repeat(100) { if (!AccessibilityCoreService.isRunning()) delay(100) }
            assertTrue(AccessibilityCoreService.isRunning())
            val controller = ControlledGesture()
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context), gestureController = controller)
            val args = JsonObject().apply { addProperty("text", "node-gesture-target") }
            open()
            controller.outcome = GestureController.GestureOutcome.INTERRUPTED
            val interrupted = JsonParser.parseString(skill.execute(ToolCall("interrupted", "phone_click_element", args)).content).asJsonObject
            assertFalse(interrupted.get("success").asBoolean)
            assertFalse(interrupted.get("retryable").asBoolean)
            assertEquals("accessibility_gesture", interrupted.get("method").asString)
            delay(500); assertTrue("Interrupted click must not fall through to ADB", visible("node-taps:0"))
            open()
            controller.outcome = GestureController.GestureOutcome.REJECTED
            val rejected = JsonParser.parseString(skill.execute(ToolCall("rejected", "phone_click_element", args)).content).asJsonObject
            assertTrue(rejected.toString(), rejected.get("success").asBoolean)
            delay(500); assertTrue("Rejected click should fall through to ADB", visible("node-taps:1"))
        } finally { adb.disconnect() }
    }
    @Test fun nodeLongClickUsesCurrentBoundsAndRejectsAmbiguity() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableNodeLongClick") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val context = instrumentation.targetContext
        repeat(100) { if (!AccessibilityCoreService.isRunning()) delay(100) }
        assertTrue(AccessibilityCoreService.isRunning())
        launch(context)
        val root = requireNotNull(AccessibilityCoreService.instance?.rootInActiveWindow)
        val nodes = root.findAccessibilityNodeInfosByText("Scroll item 0")
        val bounds = android.graphics.Rect().also { nodes.single().getBoundsInScreen(it) }
        nodes.forEach { it.recycle() }; root.recycle()
        val controller = ControlledGesture().apply { outcome = GestureController.GestureOutcome.COMPLETED }
        val skill = PhoneAutomationSkill(context, gestureController = controller)
        val args = JsonObject().apply { addProperty("text", "Scroll item 0"); addProperty("duration_ms", 600); addProperty("fraction_x", 0.25); addProperty("fraction_y", 0.75) }
        val result = skill.execute(ToolCall("node", "phone_long_click_element", args))
        assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
        assertEquals(bounds.left + (bounds.width() * 0.25).toInt(), controller.longX)
        assertEquals(bounds.top + (bounds.height() * 0.75).toInt(), controller.longY)
        assertEquals(1, controller.calls)
        val ambiguous = skill.execute(ToolCall("ambiguous", "phone_long_click_element", JsonObject().apply { addProperty("text", "Scroll item") }))
        assertTrue(ambiguous.isError)
        assertEquals("Ambiguous node must not dispatch", 1, controller.calls)
    }

    @Test fun nodeLongClickActuallyPressesTarget() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableNodeLongClick") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val context = instrumentation.targetContext
        repeat(100) { if (!AccessibilityCoreService.isRunning()) delay(100) }
        assertTrue(AccessibilityCoreService.isRunning())
        launch(context)
        val result = PhoneAutomationSkill(context).execute(ToolCall("real-node", "phone_long_click_element", JsonObject().apply {
            addProperty("text", "Scroll item 0"); addProperty("duration_ms", 700)
        }))
        assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
        assertTrue("Target must receive the long press", visible("Long pressed item 0"))
    }

    @Test fun legacyGlobalScrollSupportsLongAccessibilityGesture() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLongScroll") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val context = instrumentation.targetContext
        repeat(100) { if (!AccessibilityCoreService.isRunning()) delay(100) }
        assertTrue("Accessibility service must be running", AccessibilityCoreService.isRunning())
        launch(context)
        assertTrue(visible("Scroll item 0"))
        val started = android.os.SystemClock.elapsedRealtime()
        val result = PhoneAutomationSkill(context).execute(ToolCall("long-scroll", "phone_scroll", JsonObject().apply {
            addProperty("direction", "up"); addProperty("distance_percent", 90)
            addProperty("legacy_global_duration", 31_000.0)
        }))
        val elapsed = android.os.SystemClock.elapsedRealtime() - started
        val response = JsonParser.parseString(result.content).asJsonObject
        assertTrue(result.content, !result.isError && response.get("success").asBoolean)
        assertEquals("accessibility", response.get("method").asString)
        assertTrue("Gesture ended early: ${elapsed}ms", elapsed >= 31_000)
        assertFalse("The fixture should actually scroll", visible("Scroll item 0"))
    }

    @Test fun rejectedDispatchFallsBackButInterruptedDispatchDoesNot() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull()
        assumeTrue("A disposable device and local ADB bridge are required", port != null && port in 1..65535)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val context = instrumentation.targetContext
        repeat(100) { if (!AccessibilityCoreService.isRunning()) delay(100) }
        assertTrue("Accessibility must be enabled for real node lookup", AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isConnected)
            val controller = ControlledGesture()
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context), gestureController = controller)
            val arguments = JsonObject().apply {
                addProperty("direction", "up"); addProperty("node_scope", true); addProperty("desc", "scroll-fixture")
                addProperty("distance_percent", 75); addProperty("duration_ms", 500)
            }
            launch(context)
            assertTrue("First item must initially be visible", visible("Scroll item 0"))
            controller.outcome = GestureController.GestureOutcome.REJECTED
            val rejected = JsonParser.parseString(skill.execute(ToolCall("reject", "phone_scroll", arguments)).content).asJsonObject
            assertEquals(1, controller.calls)
            assertTrue("Rejected dispatch should execute ADB fallback", rejected.get("success").asBoolean)
            delay(500)
            assertFalse("ADB fallback should actually scroll the target", visible("Scroll item 0"))

            launch(context)
            assertTrue("Target should be reset before interruption", visible("Scroll item 0"))
            controller.outcome = GestureController.GestureOutcome.INTERRUPTED
            val interrupted = JsonParser.parseString(skill.execute(ToolCall("interrupt", "phone_scroll", arguments)).content).asJsonObject
            assertEquals(2, controller.calls)
            assertFalse(interrupted.get("success").asBoolean)
            assertFalse(interrupted.get("retryable").asBoolean)
            delay(700)
            assertTrue("An interrupted gesture must not be repeated by ADB", visible("Scroll item 0"))
        } finally { adb.disconnect() }
    }

    private suspend fun launch(context: Context) {
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        delay(1_000)
    }

    private fun visible(text: String): Boolean {
        val root = AccessibilityCoreService.instance?.rootInActiveWindow
        assertNotNull("Target window must be accessible", root)
        return try {
            val matches = root!!.findAccessibilityNodeInfosByText(text)
            try { matches.any { it.text?.toString() == text && it.isVisibleToUser } } finally { matches.forEach { it.recycle() } }
        } finally { root?.recycle() }
    }

    private class ControlledGesture : GestureController() {
        var outcome = GestureOutcome.REJECTED
        var calls = 0
        var longX = -1
        var longY = -1
        override fun clickWithOutcome(x: Int, y: Int, callback: (GestureOutcome) -> Unit, displayId: Int) {
            calls++; callback(outcome)
        }
        override fun longClickWithOutcome(x: Int, y: Int, durationMs: Long, callback: (GestureOutcome) -> Unit, displayId: Int) {
            calls++; longX = x; longY = y; callback(outcome)
        }
        override fun swipeWithOutcome(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long,
            callback: (GestureOutcome) -> Unit, displayId: Int) {
            calls++
            callback(outcome)
        }
    }
}
