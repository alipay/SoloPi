package com.alipay.pi.testing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.alipay.pi.service.accessibility.GestureController
import com.alipay.pi.service.accessibility.ChatBroadcastReceiver
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.JsonObject
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import java.util.UUID
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneAgentGateInstrumentedTest {
    @Test fun modernAndroidWithoutLocalAdbReportsVirtualFeaturesUnavailable() = runBlocking {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        assumeTrue(!app.adbManager.isConnected)
        val result = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
            .agent().execute(mapOf("type" to "capabilities"), false)
        assertTrue(result.success)
        assertFalse(result.data.get("screenshotAvailable").asBoolean)
        for (field in listOf("virtualScreenshotAvailable", "virtualVisualClickAvailable", "virtualVisualScrollAvailable"))
            assertFalse(result.data.get(field).asBoolean)
        assertTrue(result.data.get("virtualOcrBundled").asBoolean)
    }
    @Test fun olderAndroidReportsVirtualFeaturesUnavailable() = runBlocking {
        assumeTrue(android.os.Build.VERSION.SDK_INT < 34)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val agent = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).agent()
        val result = agent.execute(mapOf("type" to "capabilities"), false)
        assertTrue(result.success)
        assertFalse(result.data.get("screenshotAvailable").asBoolean)
        for (field in listOf("virtualScreenshotAvailable", "virtualVisualClickAvailable", "virtualVisualScrollAvailable"))
            assertFalse(result.data.get(field).asBoolean)
        assertTrue(result.data.get("virtualOcrBundled").asBoolean)
        assertFalse(result.data.getAsJsonArray("screenModes").any { it.asString == "virtual" })
    }
    @Test fun namedScreenshotIsBlockedDuringLiveControl() = runBlocking {
        val gate = TestOperationGate()
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext, operationGate = gate)
        assertTrue(gate.tryStartLiveControl())
        try {
            val result = skill.execute(ToolCall("named", "phone_screenshot", JsonObject().apply {
                addProperty("legacy_screenshot_name", "fixture")
            }))
            assertTrue(result.isError && result.content.contains("live control"))
        } finally { gate.finishLiveControl() }
    }
    @Test fun namedScreenshotIsBlockedDuringAgentSession() = runBlocking {
        val gate = TestOperationGate()
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext, operationGate = gate)
        assertTrue(gate.tryStartAgent("agent"))
        try {
            val named = skill.execute(ToolCall("named", "phone_screenshot", JsonObject().apply {
                addProperty("legacy_screenshot_name", "fixture")
            }))
            assertTrue(named.isError && named.content.contains("Agent session"))
            val ordinary = skill.execute(ToolCall("ordinary", "phone_screenshot", JsonObject()))
            assertFalse(ordinary.isError && ordinary.content.contains("Agent session"))
        } finally { assertTrue(gate.finishAgent("agent")) }
    }
    @Test fun disconnectedAdbSwipeReportsTransportEndWithoutAssumingRemoteCompletion() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull()
        assumeTrue("Disposable emulator and local ADB bridge are required", port != null && port in 1..65535)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        delay(500)
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isConnected)
            val gate = TestOperationGate()
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context), operationGate = gate)
            val args = JsonObject().apply { addProperty("command", "input swipe 100 100 200 200 5000") }
            val call = async(Dispatchers.Default) { skill.execute(ToolCall("adb-disconnect", "phone_shell", args)) }
            fun inputRunning(): Boolean {
                val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("ps -A -o ARGS")
                val processes = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
                return processes.lineSequence().any { it.contains("com.android.commands.input.Input swipe 100 100 200 200 5000") }
            }
            withTimeout(5_000) { while (!inputRunning()) delay(100) }
            assertFalse(gate.tryStartAgent("agent"))
            adb.disconnect()
            withTimeout(8_000) { call.join() }
            assertTrue("The finished call should release the phone-action lease", gate.tryStartAgent("agent"))
            try { assertFalse("Agent cannot overlap a still-running ADB input process", inputRunning()) }
            finally { gate.finishAgent("agent") }
        } finally { adb.disconnect() }
    }

    @Test fun cancelledAdbSwipeDoesNotReleaseGateWhileCommandRuns() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull()
        assumeTrue("Disposable emulator and local ADB bridge are required", port != null && port in 1..65535)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(500)
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isConnected)
            val gate = TestOperationGate()
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context), operationGate = gate)
            val args = JsonObject().apply { addProperty("command", "input swipe 100 100 200 200 3000") }
            val call = async(Dispatchers.Default) { skill.execute(ToolCall("adb-swipe", "phone_shell", args)) }
            delay(500)
            assertFalse("ADB command must own the gate", gate.tryStartAgent("agent"))
            val cancelledAt = SystemClock.elapsedRealtime()
            call.cancel()
            assertFalse("Cancellation must not release a running command", gate.tryStartAgent("agent"))
            withTimeout(8_000) { call.join() }
            assertTrue("The in-flight ADB swipe should finish before cancellation completes",
                SystemClock.elapsedRealtime() - cancelledAt >= 1_000)
            assertTrue(gate.tryStartAgent("agent"))
            assertTrue(gate.finishAgent("agent"))
        } finally {
            adb.disconnect()
        }
    }

    @Test fun agentBlocksPhoneMutationFamiliesBeforeArgumentProcessing() = runBlocking {
        val gate = TestOperationGate()
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext, operationGate = gate)
        val mutating = listOf(
            "phone_click", "phone_long_click", "phone_swipe", "phone_multi_click", "phone_gesture", "phone_pinch",
            "phone_click_element", "phone_click_if_exists", "phone_handle_alert", "phone_input_text",
            "phone_input_text_at", "phone_press_enter", "phone_hide_keyboard", "phone_press_back",
            "phone_press_home", "phone_press_recents", "phone_open_notifications", "phone_scroll",
            "phone_focus_element", "phone_click_image", "phone_open_app", "phone_force_stop_app",
            "phone_reload_app", "phone_clear_app_data", "phone_open_scheme", "phone_shell", "phone_reveal_and_wait_for_element",
            "phone_adb_connect", "phone_adb_disconnect", "phone_adb_pair"
        )
        val registered = skill.getToolDefinitions().map { it.name }.toSet()
        assertTrue("Every tested operation must be registered", registered.containsAll(mutating))
        assertTrue(gate.tryStartAgent("agent"))
        try {
            mutating.forEach { name ->
                val result = skill.execute(ToolCall(name, name, JsonObject()))
                assertTrue("$name must be blocked", result.isError && result.content.contains("Agent session"))
            }
        } finally {
            assertTrue(gate.finishAgent("agent"))
        }
    }

    @Test fun timedOutGestureKeepsGateUntilItsLateCallback() = runBlocking {
        val gate = TestOperationGate()
        val pending = CompletableDeferred<(GestureController.GestureOutcome) -> Unit>()
        val controller = object : GestureController() {
            override fun swipeWithOutcome(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long,
                callback: (GestureOutcome) -> Unit, displayId: Int) {
                pending.complete(callback)
            }
        }
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext,
            gestureController = controller, operationGate = gate, swipeAccessibilityAvailable = { true })
        val args = JsonObject().apply {
            addProperty("start_x", 100); addProperty("start_y", 100)
            addProperty("end_x", 200); addProperty("end_y", 200); addProperty("duration_ms", 50)
        }
        val call = async { skill.execute(ToolCall("swipe-timeout", "phone_swipe", args)) }
        val complete = withTimeout(10_000) { pending.await() }
        val result = withTimeout(8_000) { call.await() }
        assertTrue(result.content.contains("interrupted"))
        assertFalse(gate.tryStartAgent("agent"))
        complete(GestureController.GestureOutcome.INTERRUPTED)
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }

    @Test fun cancelledLocalShellKeepsGateUntilProcessFinishes() = runBlocking {
        val gate = TestOperationGate()
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext, operationGate = gate)
        val args = JsonObject().apply { addProperty("command", "sleep 3") }
        val call = async(Dispatchers.Default) { skill.execute(ToolCall("shell", "phone_shell", args)) }
        delay(500)
        assertFalse("The running shell command must own the gate", gate.tryStartAgent("agent"))
        call.cancel()
        assertFalse("Cancellation must not release a still-running command", gate.tryStartAgent("agent"))
        withTimeout(8_000) { call.join() }
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }

    @Test fun broadcastBatchUsesApplicationAgentGate() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val gate = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).gate()
        val finished = CompletableDeferred<Unit>()
        val marker = "phone-gate-test-${UUID.randomUUID()}"
        assertTrue(gate.tryStartAgent("broadcast-gate-test"))
        try {
            Log.i("ChatBroadcastReceiver", marker)
            val intent = Intent(app, ChatBroadcastReceiver::class.java).apply {
                action = ChatBroadcastReceiver.ACTION_SEND_CHAT
                putExtra(ChatBroadcastReceiver.EXTRA_BATCH, "[{\"action\":\"open_app\"}]")
            }
            app.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { finished.complete(Unit) }
            }, null, 0, null, null)
            withTimeout(10_000) { finished.await() }
            val descriptor = instrumentation.uiAutomation.executeShellCommand(
                "logcat -d -s ChatBroadcastReceiver:I '*:S'"
            )
            val log = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
            assertTrue(log.substringAfter(marker, "").contains("Batch tool phone_open_app result: Phone action unavailable while an Agent session or live control is active"))
        } finally {
            assertTrue(gate.finishAgent("broadcast-gate-test"))
        }
    }

    @Test fun registeredPhoneToolSharesTheApplicationAgentGate() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val gate = dependencies.gate()
        val skill = requireNotNull(dependencies.registry().getSkillById("builtin_phone_automation"))
        assertTrue(gate.tryStartAgent("registered-tool-test"))
        try {
            val result = skill.execute(ToolCall("action", "phone_open_app", JsonObject()))
            assertTrue(result.isError)
            assertTrue(result.content.contains("Agent session"))
        } finally {
            assertTrue(gate.finishAgent("registered-tool-test"))
        }
    }

    @Test fun registeredSecondaryReadSharesAgentGateBeforeDisplayCreation() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSecondaryGate") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val gate = dependencies.gate()
        val skill = requireNotNull(dependencies.registry().getSkillById("builtin_secondary_display"))
        var createCalls = 0
        val display = DisplayControlContext {
            createCalls++
            Result.failure(IllegalStateException("test display creation rejected"))
        }
        val call = ToolCall("secondary-read", "secondary_get_ui_tree", JsonObject())
        assertTrue(gate.tryStartAgent("secondary-gate-test"))
        try {
            val blocked = withContext(display) { skill.execute(call) }
            assertTrue(blocked.isError)
            assertTrue(blocked.content.contains("Agent session"))
            assertTrue(createCalls == 0)
        } finally { assertTrue(gate.finishAgent("secondary-gate-test")) }
        val allowed = withContext(display) { skill.execute(call) }
        assertTrue(allowed.isError)
        assertTrue(createCalls == 1)
        assertTrue(gate.tryStartAgent("secondary-gate-test"))
        assertTrue(gate.finishAgent("secondary-gate-test"))
        display.close()
        Unit
    }

    @Test fun registeredSecondaryReadCreatesAndReleasesRealDisplayOnlyAfterAgentEnds() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("localAdbPort")?.toIntOrNull()
        assumeTrue(args.getString("disposableSecondaryReal") == "1" && android.os.Build.VERSION.SDK_INT >= 34 && port != null)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val gate = dependencies.gate()
        val skill = requireNotNull(dependencies.registry().getSkillById("builtin_secondary_display"))
        val display = DisplayControlContext(SecondaryDisplayManager(app, app.adbManager))
        val call = ToolCall("secondary-read-real", "secondary_get_ui_tree", JsonObject())
        try {
            withTimeout(15_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", requireNotNull(port))
                    delay(250)
                }
            }
            assertTrue(gate.tryStartAgent("secondary-real-test"))
            try {
                val blocked = withContext(display) { skill.execute(call) }
                assertTrue(blocked.isError && blocked.content.contains("Agent session"))
                assertTrue(display.activeDisplayId() == null)
            } finally { assertTrue(gate.finishAgent("secondary-real-test")) }
            withContext(display) { skill.execute(call) }
            val created = display.activeDisplayId()
            assertTrue(created != null && created > 0)
            val fixture = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage("com.alipay.pi.test").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            assertTrue("Fixture must start on the secondary display", display.startActivity(fixture) == 0)
            withTimeout(15_000) {
                while (true) {
                    val tree = withContext(display) { skill.execute(call) }
                    if (!tree.isError && tree.content.contains("Scroll item 0")) break
                    delay(300)
                }
            }
            assertTrue(display.close())
            val manager = app.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            withTimeout(10_000) {
                while (manager.getDisplay(requireNotNull(created)) != null) delay(100)
            }
            assertTrue(gate.tryStartAgent("secondary-real-test"))
            assertTrue(gate.finishAgent("secondary-real-test"))
        } finally {
            display.close()
            app.adbManager.disconnect()
        }
        Unit
    }

    @Test fun cancelledCallerKeepsLeaseUntilGestureCallback() = runBlocking {
        val gate = TestOperationGate()
        val pending = CompletableDeferred<(GestureController.GestureOutcome) -> Unit>()
        val controller = object : GestureController() {
            override fun swipeWithOutcome(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long,
                callback: (GestureOutcome) -> Unit, displayId: Int) {
                pending.complete(callback)
            }
        }
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext,
            gestureController = controller, operationGate = gate, swipeAccessibilityAvailable = { true })
        val args = JsonObject().apply {
            addProperty("start_x", 100); addProperty("start_y", 100)
            addProperty("end_x", 200); addProperty("end_y", 200); addProperty("duration_ms", 500)
        }
        val call = async { skill.execute(ToolCall("swipe", "phone_swipe", args)) }
        val complete = withTimeout(10_000) { pending.await() }
        call.cancelAndJoin()
        assertFalse(gate.tryStartAgent("agent"))
        complete(GestureController.GestureOutcome.INTERRUPTED)
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }

    @Test fun activeAgentBlocksMutationButPermitsStatusAndReleasesAfterward() = runBlocking {
        val gate = TestOperationGate()
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext, operationGate = gate)
        assertTrue(gate.tryStartAgent("agent"))
        val action = ToolCall("action", "phone_open_app", JsonObject())
        val blocked = skill.execute(action)
        assertTrue(blocked.isError)
        assertTrue(blocked.content.contains("Agent session"))
        val status = skill.execute(ToolCall("status", "check_accessibility_status", JsonObject()))
        assertFalse(status.isError)
        assertTrue(gate.finishAgent("agent"))
        val after = skill.execute(action)
        assertTrue(after.isError)
        assertFalse(after.content.contains("Agent session"))
        assertTrue(gate.tryStartExecution())
        try {
            val duringReplay = skill.execute(action)
            assertTrue(duringReplay.isError)
            assertFalse(duringReplay.content.contains("Agent session"))
        } finally {
            gate.finishExecution()
        }
    }
}
