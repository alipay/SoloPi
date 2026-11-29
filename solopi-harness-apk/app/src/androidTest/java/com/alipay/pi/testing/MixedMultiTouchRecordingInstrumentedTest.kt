package com.alipay.pi.testing

import android.app.UiAutomation
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in, disposable emulator test; input is supplied by the external test fixture. */
@RunWith(AndroidJUnit4::class)
class MixedMultiTouchRecordingInstrumentedTest {
    @Test fun recordsMultitouchAroundOverlayAction() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableMixedMultitouch") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = automation.executeShellCommand(command).use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        }
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
        shell("settings put secure accessibility_enabled 1")
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        withTimeout(20_000) { while (!app.adbManager.isLocalConnected) { app.adbManager.connect("127.0.0.1", port); delay(100) } }
        assertFalse(coordinator.state.value.isRecording || coordinator.state.value.hasDraft)
        try {
            assertEquals(RecordingStartResult.STARTED, coordinator.startTarget("com.alipay.pi.test", "mixed multitouch", null,
                rawTouchMode = true, rawMultiTouchMode = true))
            instrumentation.sendStatus(1, Bundle().apply { putString("mixedMultitouch", "READY") })
            withTimeout(60_000) { while (coordinator.state.value.steps.count { it.toolName == "phone_recorded_multi_touch" } < 2 ||
                    coordinator.state.value.steps.none { it.toolName == "phone_reveal_and_wait_for_element" }) delay(100) }
            coordinator.stopAndAwait(coordinator.state.value.recordingId)
            val steps = coordinator.state.value.steps
            assertEquals(listOf("phone_open_app", "phone_recorded_multi_touch", "phone_reveal_and_wait_for_element",
                "phone_recorded_multi_touch"), steps.map { it.toolName })
            val id = deps.tests().saveCase("mixed multitouch fixture", "", steps, "com.alipay.pi.test")
            instrumentation.sendStatus(1, Bundle().apply { putString("mixedMultitouchCaseId", id) })
        } finally { coordinator.discard(); app.adbManager.disconnect() }
    }
}
