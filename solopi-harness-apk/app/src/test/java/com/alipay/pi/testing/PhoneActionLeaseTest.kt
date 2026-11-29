package com.alipay.pi.testing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneActionLeaseTest {
    @Test fun recordingAndReplayExcludeWechatWhileItsCleanupIsPending() {
        val gate = TestOperationGate()
        assertTrue(gate.tryStartRecording())
        assertNull(gate.tryStartPhoneAction(blocksRecordingAndReplay = true))
        gate.finishRecording()
        assertTrue(gate.tryStartExecution())
        assertNull(gate.tryStartPhoneAction(blocksRecordingAndReplay = true))
        gate.finishExecution()

        val chatLease = requireNotNull(gate.tryStartPhoneAction(blocksRecordingAndReplay = true))
        val cleanup = requireNotNull(chatLease.retain())
        assertFalse(gate.tryStartRecording())
        assertFalse(gate.tryStartExecution())
        chatLease.close()
        assertFalse(gate.tryStartRecording())
        assertFalse(gate.tryStartExecution())
        cleanup.close()
        assertTrue(gate.tryStartRecording())
        gate.finishRecording()
        assertTrue(gate.tryStartExecution())
        gate.finishExecution()
    }

    @Test fun liveControlAndPhoneActionsExcludeEachOtherUntilCallbacksFinish() {
        val gate = TestOperationGate()
        val action = gate.tryStartPhoneAction()!!
        val callback = action.retain()!!
        action.close()
        assertFalse(gate.tryStartLiveControl())
        callback.close()
        assertTrue(gate.tryStartLiveControl())
        assertNull(gate.tryStartPhoneAction())
        gate.finishLiveControl()
        val next = gate.tryStartPhoneAction()
        assertNotNull(next)
        next!!.close()
        assertTrue(gate.tryStartExecution())
        val replayAction = gate.tryStartPhoneAction()
        assertNotNull(replayAction)
        replayAction!!.close()
        gate.finishExecution()
    }

    @Test fun callbackKeepsLeaseAfterCallerReturnsAndDispatchFailureReleasesIt() {
        val gate = TestOperationGate()
        val caller = gate.tryStartPhoneAction()!!
        lateinit var complete: (Boolean) -> Unit
        var delivered = false
        caller.dispatch<Boolean>({ complete = it }) { delivered = it }
        caller.close()
        assertFalse(gate.tryStartAgent("agent"))
        complete(true)
        assertTrue(delivered)
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))

        val failing = gate.tryStartPhoneAction()!!
        try {
            failing.dispatch<Boolean>({ throw IllegalStateException("dispatch failed") }) { }
        } catch (_: IllegalStateException) { }
        failing.close()
        assertTrue(gate.tryStartAgent("agent"))
    }

    @Test fun retainedAsyncActionOutlivesItsCaller() {
        val gate = TestOperationGate()
        val caller = gate.tryStartPhoneAction()!!
        val pendingCallback = caller.retain()!!
        caller.close()
        assertNull(caller.retain())
        assertFalse(gate.tryStartAgent("agent"))
        pendingCallback.close()
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }

    @Test fun agentWaitsForEveryActionAndClosedLeaseCannotReleaseAnother() {
        val gate = TestOperationGate()
        val first = gate.tryStartPhoneAction()!!
        val second = gate.tryStartPhoneAction()!!
        assertFalse(gate.tryStartAgent("agent"))
        first.close()
        first.close()
        assertFalse(gate.tryStartAgent("agent"))
        second.close()
        assertTrue(gate.tryStartAgent("agent"))
        assertNull(gate.tryStartPhoneAction())
        assertFalse(gate.finishAgent("other"))
        assertTrue(gate.finishAgent("agent"))
        val next = gate.tryStartPhoneAction()
        assertNotNull(next)
        next!!.close()
    }

    @Test fun concurrentAgentAndActionCannotBothAcquire() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(200) {
                val gate = TestOperationGate()
                val start = CountDownLatch(1)
                val agent = executor.submit<Boolean> { start.await(); gate.tryStartAgent("agent") }
                val action = executor.submit<TestOperationGate.PhoneActionLease?> { start.await(); gate.tryStartPhoneAction() }
                start.countDown()
                val agentAcquired = agent.get(5, TimeUnit.SECONDS)
                val actionLease = action.get(5, TimeUnit.SECONDS)
                assertTrue(agentAcquired xor (actionLease != null))
                actionLease?.close()
                if (agentAcquired) assertTrue(gate.finishAgent("agent"))
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
