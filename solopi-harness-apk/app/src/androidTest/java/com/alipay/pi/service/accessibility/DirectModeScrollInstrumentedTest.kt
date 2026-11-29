package com.alipay.pi.service.accessibility

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.testing.RecordingStartResult
import com.alipay.pi.testing.ReplayOptions
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DirectModeScrollInstrumentedTest {
    @Test fun directScrollRecordsAndReplaysWithoutFloatingControls() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableDirectSwipe") == "1")
        val app = instrumentation.targetContext.applicationContext
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val recording = deps.recording()
        val settings = deps.soloPiSettings()
        val original = settings.settingsFlow.first().automationFloatingControls
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        suspend fun snapshot(): RecordingNodeTreeSnapshot.Snapshot = withTimeout(5_000) {
            var value: RecordingNodeTreeSnapshot.Snapshot? = null
            while (value == null) { value = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test"); if (value == null) delay(50) }
            value
        }
        fun positions(s: RecordingNodeTreeSnapshot.Snapshot) = s.nodes.filter { it.visible && !it.text.isNullOrBlank() }.map { it.text to it.bounds }.toSet()
        var caseId: String? = null
        var runId: String? = null
        try {
            settings.updateSetting { it.copy(automationFloatingControls = false) }
            assertEquals(RecordingStartResult.STARTED, recording.startTarget("com.alipay.pi.test", "direct scroll", null))
            assertFalse(recording.state.value.floatingControlsEnabled)
            val recordingOverlay = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }.get(service)
            val recordingControls = RecordingActionOverlay::class.java.getDeclaredField("controls").apply { isAccessible = true }
            assertNull("Direct recording must not create floating controls", recordingControls.get(recordingOverlay))
            val before = snapshot()
            val metrics = app.resources.displayMetrics
            val x = metrics.widthPixels / 2
            instrumentation.sendStatus(1, android.os.Bundle().apply { putString("directSwipe", "$x ${metrics.heightPixels * 3 / 4} $x ${metrics.heightPixels / 3}") })
            withTimeout(20_000) { while (recording.state.value.steps.none { it.toolName == "phone_scroll" } && recording.state.value.isRecording) delay(50) }
            recording.stopAndAwait()
            val scroll = recording.state.value.steps.single { it.toolName == "phone_scroll" }
            assertTrue("Direct swipe must move the target", positions(before) != positions(snapshot()))
            app.startActivity(Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val replayBefore = withTimeout(5_000) {
                var value = snapshot()
                while (positions(value) != positions(before)) { delay(50); value = snapshot() }
                value
            }
            caseId = deps.tests().saveCase("direct scroll fixture", "", listOf(TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 3)), scroll), targetPackage = "com.alipay.pi.test")
            val replay = async { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            withTimeout(10_000) { while (service.testOperationGate.currentExecutionToken() == null) delay(50) }
            val replayOverlay = AccessibilityCoreService::class.java.getDeclaredField("replayControlOverlay").apply { isAccessible = true }.get(service)
            val replayRoot = ReplayControlOverlay::class.java.getDeclaredField("root").apply { isAccessible = true }
            assertNull("Direct replay must not create floating controls", replayRoot.get(replayOverlay))
            runId = withTimeout(30_000) { replay.await() }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            withTimeout(5_000) { while (positions(replayBefore) == positions(snapshot())) delay(50) }
        } finally {
            recording.discard()
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }
}
