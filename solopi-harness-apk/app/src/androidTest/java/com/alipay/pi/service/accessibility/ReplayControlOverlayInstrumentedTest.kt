package com.alipay.pi.service.accessibility

import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ReplayControlOverlayInstrumentedTest {
    @Test fun replayControlsStopOnlyTheirSessionAndAreRemoved() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableReplayOverlay") == "1")
        val app = instrumentation.targetContext.applicationContext
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        var service = withTimeout(20_000) {
            while (AccessibilityCoreService.instance == null) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val settings = service.soloPiSettingsRepository
        val previous = settings.settingsFlow.first().automationFloatingControls
        val overlayField = AccessibilityCoreService::class.java.getDeclaredField("replayControlOverlay").apply { isAccessible = true }
        val rootField = ReplayControlOverlay::class.java.getDeclaredField("root").apply { isAccessible = true }
        val dialogField = ReplayControlOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
        val reconnect = AccessibilityCoreService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }
        fun root(): ViewGroup? = rootField.get(overlayField.get(service)) as? ViewGroup
        val systemReconnect = InstrumentationRegistry.getArguments().getString("disposableSystemReconnect") == "1"
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = automation.executeShellCommand(command).use {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() }
        }
        suspend fun reconnectService() {
            if (!systemReconnect) {
                instrumentation.runOnMainSync { reconnect.invoke(service) }
                return
            }
            val oldService = service
            shell("settings delete secure enabled_accessibility_services")
            withTimeout(10_000) { while (AccessibilityCoreService.instance === oldService) delay(50) }
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            shell("settings put secure accessibility_enabled 1")
            service = withTimeout(15_000) {
                while (AccessibilityCoreService.instance == null || AccessibilityCoreService.instance === oldService) delay(50)
                requireNotNull(AccessibilityCoreService.instance)
            }
        }
        val caseId = UUID.randomUUID().toString()
        var runId: String? = null
        var secondRunId: String? = null
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            deps.tests().saveCase("overlay fixture", "", listOf(TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 60))), id = caseId)
            val running = async { deps.engine().runSingleCase(caseId, includePostProcessing = false) }
            withTimeout(15_000) { while (root() == null) delay(50) }
            var panel = requireNotNull(root())
            var drag = (panel.getChildAt(0) as ViewGroup).getChildAt(0)
            assertEquals(View.GONE, panel.getChildAt(1).visibility)
            assertEquals(0.5f, drag.alpha, 0f)
            assertEquals((app.resources.displayMetrics.widthPixels - (48 * app.resources.displayMetrics.density).toInt()).coerceAtLeast(0),
                (panel.layoutParams as android.view.WindowManager.LayoutParams).x)
            if (InstrumentationRegistry.getArguments().getString("overlayVisualCapture") == "1") {
                instrumentation.sendStatus(1, android.os.Bundle().apply { putString("overlayVisual", "READY") })
                delay(8_000)
            }
            settings.updateSetting { it.copy(automationFloatingControls = false) }
            delay(300)
            assertNotNull("Current replay retains its controls", root())
            val oldPanel = panel
            reconnectService()
            withTimeout(5_000) { while (root() == null || root() === oldPanel) delay(50) }
            panel = requireNotNull(root())
            drag = (panel.getChildAt(0) as ViewGroup).getChildAt(0)
            assertEquals("Reconnected service restores the session's original mode", View.GONE, panel.getChildAt(1).visibility)
            fun tap(view: View) {
                val point = IntArray(2)
                instrumentation.runOnMainSync { view.getLocationOnScreen(point); point[0] += view.width / 2; point[1] += view.height / 2 }
                automation.executeShellCommand("input tap ${point[0]} ${point[1]}").use {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() }
                }
            }
            suspend fun openMenu(): android.app.AlertDialog {
                tap(drag)
                return withTimeout(5_000) {
                    while (dialogField.get(overlayField.get(service)) == null) delay(50)
                    dialogField.get(overlayField.get(service)) as android.app.AlertDialog
                }
            }
            val cancelled = openMenu()
            if (InstrumentationRegistry.getArguments().getString("replayMenuVisualCapture") == "1") {
                instrumentation.sendStatus(1, android.os.Bundle().apply { putString("replayMenuVisual", "READY") })
                delay(15_000)
            }
            assertEquals((225 * app.resources.displayMetrics.density).toInt().coerceAtMost(app.resources.displayMetrics.widthPixels), cancelled.window!!.attributes.width)
            assertEquals(0, cancelled.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val action = cancelled.listView.getChildAt(0) as android.widget.TextView
            assertNotNull("Replay action should display the original-style icon", action.compoundDrawables[0])
            instrumentation.runOnMainSync { cancelled.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick() }
            assertTrue("Cancelling the menu must keep replay active", running.isActive)
            val stopMenu = openMenu()
            val stopItem = withTimeout(5_000) { while (stopMenu.listView.getChildAt(0) == null) delay(50); stopMenu.listView.getChildAt(0) }
            tap(stopItem)
            runId = withTimeout(20_000) { running.await() }
            assertEquals(TestStatus.ABORTED, deps.tests().getReportsByRun(requireNotNull(runId)).single().status)
            assertNull(root())
            val second = async { deps.engine().runSingleCase(caseId, includePostProcessing = false) }
            withTimeout(15_000) { while (service.testOperationGate.currentExecutionToken() == null) delay(50) }
            delay(500)
            assertNull("Disabled mode must not show replay controls", root())
            reconnectService()
            assertNull("Reconnection must not restore controls for a disabled session", root())
            instrumentation.runOnMainSync { stopMenu.listView.performItemClick(stopMenu.listView.getChildAt(0), 0, stopMenu.listView.adapter.getItemId(0)) }
            delay(500)
            assertTrue("A control from the previous session must not stop this replay", second.isActive)
            deps.engine().cancelReplay()
            secondRunId = withTimeout(20_000) { second.await() }
            assertEquals(TestStatus.ABORTED, deps.tests().getReportsByRun(requireNotNull(secondRunId)).single().status)
        } finally {
            deps.engine().cancelReplay()
            if (systemReconnect) {
                shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
                shell("settings put secure accessibility_enabled 1")
            }
            runId?.let { deps.tests().deleteRun(it) }
            secondRunId?.let { deps.tests().deleteRun(it) }
            deps.tests().deleteCase(caseId)
            settings.updateSetting { it.copy(automationFloatingControls = previous) }
        }
    }
}
