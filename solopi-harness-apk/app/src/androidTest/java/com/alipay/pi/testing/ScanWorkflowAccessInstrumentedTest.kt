package com.alipay.pi.testing

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.app.Activity
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.ui.scanner.ProtocolScanActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScanWorkflowAccessInstrumentedTest {
    @Test fun manualScanAndAgentExcludeEachOtherAndRespectOwnerIdentity() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val operationGate = TestOperationGate()
        val workflow = ScanWorkflowCoordinator(context, operationGate)
        val owner = Any()
        assertTrue(operationGate.tryStartAgent("test-agent"))
        assertFalse(workflow.acquireManual(owner))
        assertTrue(operationGate.finishAgent("test-agent"))
        assertTrue(workflow.acquireManual(owner))
        assertTrue(workflow.acquireManual(owner))
        assertFalse(workflow.acquireManual(Any()))
        assertFalse(operationGate.tryStartAgent("test-agent"))
        workflow.releaseManual(Any())
        assertFalse(operationGate.tryStartAgent("test-agent"))
        workflow.releaseManual(owner)
        assertTrue(operationGate.tryStartAgent("test-agent"))
        assertTrue(operationGate.finishAgent("test-agent"))
    }

    @Test fun agentAndProtocolScanExcludeEachOtherUntilThePageDetaches() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        var opened: Intent? = null
        val context = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) { opened = intent }
        }
        val operationGate = TestOperationGate()
        val workflow = ScanWorkflowCoordinator(context, operationGate)
        assertTrue(operationGate.tryStartAgent("test-agent"))
        assertEquals("agent_session_active", workflow.execute(mapOf("action" to "start", "sessionId" to "scan-a"), true).errorCode)
        assertTrue(operationGate.finishAgent("test-agent"))
        assertEquals("invalid_session_id", workflow.execute(mapOf("action" to "start", "sessionId" to "bad id"), true).errorCode)
        assertTrue(operationGate.tryStartAgent("test-agent"))
        assertTrue(operationGate.finishAgent("test-agent"))

        assertTrue(workflow.execute(mapOf("action" to "start", "sessionId" to "scan-a"), true).success)
        val generation = requireNotNull(opened).getLongExtra(ProtocolScanActivity.EXTRA_GENERATION, -1)
        lateinit var owner: Activity
        InstrumentationRegistry.getInstrumentation().runOnMainSync { owner = Activity() }
        assertTrue(workflow.attach("scan-a", generation, owner))
        assertFalse(operationGate.tryStartAgent("test-agent"))
        workflow.ready("scan-a", generation, owner)
        assertTrue(workflow.completed("scan-a", generation, owner, "fixture", "QR_CODE"))
        assertFalse(operationGate.tryStartAgent("test-agent"))
        workflow.detach("scan-a", generation, owner, changingConfiguration = false)
        assertTrue(operationGate.tryStartAgent("test-agent"))
        assertTrue(operationGate.finishAgent("test-agent"))
        assertTrue(workflow.execute(mapOf("action" to "start", "sessionId" to "scan-b"), true).success)
        assertFalse(operationGate.tryStartAgent("test-agent"))
        assertEquals("cancelled", workflow.execute(mapOf("action" to "cancel", "sessionId" to "scan-b"), true).status)
        assertTrue(operationGate.tryStartAgent("test-agent"))
        assertTrue(operationGate.finishAgent("test-agent"))
    }

    @Test fun launchFailureReleasesTheProtocolLease() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val context = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) { throw SecurityException("fixture launch rejected") }
        }
        val operationGate = TestOperationGate()
        val workflow = ScanWorkflowCoordinator(context, operationGate)
        assertEquals("failed", workflow.execute(mapOf("action" to "start", "sessionId" to "scan-failure"), true).status)
        assertTrue(operationGate.tryStartAgent("test-agent"))
        assertTrue(operationGate.finishAgent("test-agent"))
    }

    @Test fun unprotectedCallsCannotStartOrCancelAndManualOwnerBlocksStart() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val workflow = ScanWorkflowCoordinator(context, TestOperationGate())
        assertEquals("idle", workflow.execute(mapOf("action" to "status"), false).status)
        assertEquals("mutation_transport_required", workflow.execute(mapOf("action" to "start", "sessionId" to "test"), false).errorCode)
        assertEquals("mutation_transport_required", workflow.execute(mapOf("action" to "cancel", "sessionId" to "test"), false).errorCode)
        val owner = Any()
        assertTrue(workflow.acquireManual(owner))
        try {
            assertEquals("manual_scan_active", workflow.execute(mapOf("action" to "start", "sessionId" to "test"), true).errorCode)
            assertEquals("idle", workflow.execute(mapOf("action" to "status"), false).status)
        } finally { workflow.releaseManual(owner) }
        @Suppress("DEPRECATION")
        val activity = context.packageManager.getActivityInfo(ComponentName(context, ProtocolScanActivity::class.java), PackageManager.GET_META_DATA)
        assertFalse(activity.exported)
    }
}
