package com.alipay.pi.workflow.agent

import android.app.UiAutomation
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.google.gson.JsonObject
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in only: this test creates a virtual display on a disposable emulator. */
@RunWith(AndroidJUnit4::class)
class AgentVirtualSessionInstrumentedTest {
    @Test fun virtualSessionObservesAndReleasesItsDisplay() = runBlocking { runScenario(false) }
    @Test fun virtualOcrClickChangesTheDrawnPage() = runBlocking { runScenario(true) }

    private suspend fun runScenario(visual: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("localAdbPort")?.toIntOrNull()
        assumeTrue(args.getString("disposableVirtualAgent") == "1" && Build.VERSION.SDK_INT >= 34 && port != null)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val agent = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).agent()
        val owner = "disposable-agent-test-owner"
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        val fixturePath = if (visual) "files/solopi-virtual-visual-fixture" else "files/solopi-virtual-input-fixture"
        var ownsFixture = false
        var id: String? = null
        try {
            check(shell("run-as com.alipay.pi.test ls $fixturePath") != fixturePath) { "Input fixture already exists" }
            shell("run-as com.alipay.pi.test mkdir -p files")
            shell("run-as com.alipay.pi.test touch $fixturePath")
            ownsFixture = shell("run-as com.alipay.pi.test ls $fixturePath") == fixturePath
            check(ownsFixture) { "Input fixture setup failed" }
            // Only the opt-in disposable emulator and its fixed test package are touched.
            shell("input keyevent HOME")
            shell("am force-stop com.alipay.pi.test")
            withTimeout(15_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", requireNotNull(port))
                    delay(250)
                }
            }
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            shell("settings put secure accessibility_enabled 1")
            withTimeout(15_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            val capabilities = agent.execute(mapOf("type" to "capabilities"), false)
            assertTrue(capabilities.success)
            assertTrue(capabilities.data.get("screenshotAvailable").asBoolean)
            for (field in listOf("virtualScreenshotAvailable", "virtualVisualClickAvailable", "virtualVisualScrollAvailable"))
                assertTrue("$field should be available before starting a virtual session", capabilities.data.get(field).asBoolean)
            val started = agent.execute(mapOf("type" to "start", "ownerToken" to owner,
                "screenMode" to "virtual", "targetPackage" to "com.alipay.pi.test", "skipVirtualOcr" to "true",
                "idleTimeoutMs" to "120000"), true)
            assertTrue("start failed: ${started.errorCode}", started.success)
            id = started.data.getAsJsonObject("session").get("sessionId").asString
            val session = mapOf("sessionId" to requireNotNull(id), "ownerToken" to owner)
            val observation: JsonObject = withTimeout(45_000) {
                while (true) {
                    val result = agent.execute(mapOf("type" to "start-status", "ownerToken" to owner), false)
                    assertTrue("status failed: ${result.errorCode}", result.success)
                    val value = result.data.get("observation")
                    if (value != null && !value.isJsonNull) return@withTimeout value.asJsonObject
                    val state = result.data.getAsJsonObject("session")
                    check(!state.get("terminal").asBoolean) { "start terminated: ${state.get("terminalReason")}" }
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            assertTrue(observation.get("screenshotAvailable").asBoolean)
            val page = observation.getAsJsonObject("page")
            assertTrue(page.get("complete").asBoolean)
            val displayId = page.get("displayId").asInt
            assertTrue(displayId > 0)
            val displays = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            assertNotNull(displays.getDisplay(displayId))
            assertNotNull(observation.get("observationId"))
            val foreignStatus = agent.execute(session + mapOf("type" to "status", "ownerToken" to "different-test-owner"), false)
            assertEquals("owner_mismatch", foreignStatus.errorCode)
            fun findNode(node: JsonObject, predicate: (JsonObject) -> Boolean): String? {
                if (node.get("visible")?.asBoolean == true && predicate(node))
                    return node.get("nodeId")?.asString
                node.getAsJsonArray("children")?.forEach { child ->
                    findNode(child.asJsonObject, predicate)?.let { return it }
                }
                return null
            }
            suspend fun perform(before: JsonObject, step: String, parameters: Map<String, String>, pageMustChange: Boolean = true): JsonObject {
                val action = agent.execute(session + parameters + mapOf("type" to "act", "stepId" to step,
                    "observationId" to before.get("observationId").asString), true)
                assertTrue("action not accepted: ${action.errorCode}", action.success)
                return withTimeout(30_000) {
                while (true) {
                    val result = agent.execute(session + mapOf("type" to "receipt", "stepId" to step), false)
                    assertTrue("receipt unavailable: ${result.errorCode}", result.success)
                    val receipt = result.data.getAsJsonObject("receipt")
                    val status = receipt.get("status").asString
                    if (status != "accepted") {
                        assertEquals("action receipt: $receipt", "succeeded", status)
                        val settled = receipt.getAsJsonObject("settledObservation")
                        assertNotNull(settled.get("observationId"))
                        if (pageMustChange) assertTrue("action should change the observed page", settled.get("signature").asString != before.get("signature").asString)
                        return@withTimeout settled
                    }
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
                }
            }
            delay(2_000) // Allow the test Activity's initial focus and window animations to settle.
            val observed = agent.execute(session + ("type" to "observe"), false)
            assertTrue("observation failed: ${observed.errorCode}", observed.success)
            val stableObservation = observed.data.getAsJsonObject("observation")
            if (visual) {
                val lines = stableObservation.getAsJsonObject("ocr")?.getAsJsonArray("lines")
                val target = lines?.map { it.asJsonObject }?.singleOrNull {
                    it.get("text")?.asString?.replace(" ", "")?.contains("VISUALTARGET", ignoreCase = true) == true
                }
                assertNotNull("OCR must find the fixed target", target)
                val clickedVisual = perform(stableObservation, "visual-click", mapOf("action" to "click",
                    "nodeId" to requireNotNull(target).get("lineId").asString), pageMustChange = false)
                assertEquals(stableObservation.get("signature"), clickedVisual.get("signature"))
                assertNotNull(stableObservation.get("progressSignature"))
                assertNotNull(clickedVisual.get("progressSignature"))
                assertTrue("visual progress must change despite a stable accessibility tree",
                    stableObservation.get("progressSignature") != clickedVisual.get("progressSignature"))
                delay(1_000)
                val after = agent.execute(session + ("type" to "observe"), false)
                assertTrue("post-click observation failed: ${after.errorCode}", after.success)
                val postClick = after.data.getAsJsonObject("observation")
                val result = postClick.getAsJsonObject("ocr")?.getAsJsonArray("lines")
                assertTrue("OCR must observe the updated drawing: lines=$result error=${postClick.get("ocrError")}", result?.any {
                    it.asJsonObject.get("text")?.asString?.replace(" ", "")?.contains("VISUALCLICKED", ignoreCase = true) == true
                } == true)
                perform(postClick, "visual-scroll-up", mapOf("action" to "scroll", "nodeId" to "viewport-1",
                    "direction" to "up"), pageMustChange = false)
                delay(1_000)
                val afterScroll = agent.execute(session + ("type" to "observe"), false)
                assertTrue("post-scroll observation failed: ${afterScroll.errorCode}", afterScroll.success)
                val scrolled = afterScroll.data.getAsJsonObject("observation")
                val scrolledLines = scrolled.getAsJsonObject("ocr")?.getAsJsonArray("lines")
                assertTrue("OCR must observe the upward swipe result: lines=$scrolledLines error=${scrolled.get("ocrError")}",
                    scrolledLines?.any { it.asJsonObject.get("text")?.asString?.replace(" ", "")
                        ?.contains("VISUALUP", ignoreCase = true) == true } == true)
                perform(scrolled, "visual-scroll-down", mapOf("action" to "scroll", "nodeId" to "viewport-1",
                    "direction" to "down"), pageMustChange = false)
                delay(1_000)
                val afterDown = agent.execute(session + ("type" to "observe"), false)
                assertTrue("post-scroll observation failed: ${afterDown.errorCode}", afterDown.success)
                val downObservation = afterDown.data.getAsJsonObject("observation")
                val downLines = downObservation.getAsJsonObject("ocr")?.getAsJsonArray("lines")
                assertTrue("OCR must observe the downward swipe result: lines=$downLines error=${downObservation.get("ocrError")}",
                    downLines?.any { it.asJsonObject.get("text")?.asString?.replace(" ", "")
                        ?.contains("VISUALDOWN", ignoreCase = true) == true } == true)
            } else {
            val inputNode = requireNotNull(findNode(stableObservation.getAsJsonObject("page").getAsJsonObject("root")) {
                it.get("editable")?.asBoolean == true &&
                    it.get("description")?.takeUnless { description -> description.isJsonNull }?.asString == "virtual-input-fixture"
            }) { "Input fixture is not visible" }
            val typed = perform(stableObservation, "virtual-input", mapOf("action" to "input", "nodeId" to inputNode, "text" to "fixture-value"))
            assertNotNull("input must update the intended field", findNode(typed.getAsJsonObject("page").getAsJsonObject("root")) {
                it.get("description")?.takeUnless { description -> description.isJsonNull }?.asString == "virtual-input-fixture" &&
                    it.get("text")?.takeUnless { text -> text.isJsonNull }?.asString == "fixture-value"
            })
            val node = requireNotNull(findNode(typed.getAsJsonObject("page").getAsJsonObject("root")) { it.get("scrollable")?.asBoolean == true })
            val scrolled = perform(typed, "virtual-scroll", mapOf("action" to "scroll", "nodeId" to node, "direction" to "up"))
            val scrollBackNode = requireNotNull(findNode(scrolled.getAsJsonObject("page").getAsJsonObject("root")) { it.get("scrollable")?.asBoolean == true })
            val returned = perform(scrolled, "virtual-scroll-back", mapOf("action" to "scroll", "nodeId" to scrollBackNode, "direction" to "down"))
            val clickNode = requireNotNull(findNode(returned.getAsJsonObject("page").getAsJsonObject("root")) {
                it.get("clickable")?.asBoolean == true &&
                    it.get("text")?.takeUnless { text -> text.isJsonNull }?.asString == "Scroll item 5"
            }) { "Clickable fixture is not visible" }
            val clicked = perform(returned, "virtual-click", mapOf("action" to "click", "nodeId" to clickNode))
            assertNotNull("click must open the fixture's next page",
                findNode(clicked.getAsJsonObject("page").getAsJsonObject("root")) {
                    it.get("text")?.takeUnless { text -> text.isJsonNull }?.asString == "Next page taps: 0"
                })
            }
            val ended = agent.execute(session + ("type" to "end"), true)
            assertTrue("end failed: ${ended.errorCode}", ended.success)
            withTimeout(15_000) {
                while (true) {
                    val status = agent.execute(session + ("type" to "status"), false)
                    assertTrue(status.success)
                    val state = status.data.getAsJsonObject("session")
                    if (!state.get("cleanupPending").asBoolean) {
                        assertEquals(false, state.get("leaseHeld").asBoolean)
                        break
                    }
                    delay(100)
                }
            }
            withTimeout(10_000) { while (displays.getDisplay(displayId) != null) delay(100) }
        } finally {
            id?.let { agent.execute(mapOf("type" to "end", "sessionId" to it, "ownerToken" to owner), true) }
            app.adbManager.disconnect()
            if (ownsFixture) shell("run-as com.alipay.pi.test rm $fixturePath")
        }
    }
}
