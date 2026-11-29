package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlinx.coroutines.Job
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TestOperationGateTest {
    @org.junit.Test fun staleNotificationCannotCancelNewExecution() {
        val gate = TestOperationGate()
        assertTrue(gate.tryStartExecution())
        val first = requireNotNull(gate.currentExecutionToken())
        gate.finishExecution()
        assertTrue(gate.tryStartExecution())
        val second = requireNotNull(gate.currentExecutionToken())
        assertNotEquals(first, second)
        assertFalse(gate.cancelExecution(first))
        assertFalse(gate.isCancellationRequested())
        assertTrue(gate.cancelExecution(second))
        gate.finishExecution()
        assertNull(gate.currentExecutionToken())
    }

    @Test fun notificationRestorationOnlySeesCancellableExecution() {
        val gate = TestOperationGate()
        var seen: String? = null
        gate.withCancellableExecution { seen = it }
        assertNull(seen)
        assertTrue(gate.tryStartExecution())
        gate.withCancellableExecution { seen = it }
        assertEquals(gate.currentExecutionToken(), seen)
        gate.beginCompletion()
        seen = null
        gate.withCancellableExecution { seen = it }
        assertNull(seen)
        gate.finishExecution()
    }
    @org.junit.Test fun performanceAndHistoryDeletionAreMutuallyExclusive() {
        val gate = TestOperationGate()
        org.junit.Assert.assertTrue(gate.tryStartPerformance())
        org.junit.Assert.assertFalse(gate.tryStartPerformanceHistoryDeletion())
        gate.finishPerformance()
        org.junit.Assert.assertTrue(gate.tryStartPerformanceHistoryDeletion())
        org.junit.Assert.assertFalse(gate.tryStartPerformance())
        gate.finishPerformanceHistoryDeletion()
        org.junit.Assert.assertTrue(gate.tryStartPerformance())
        gate.finishPerformance()
    }
    @Test fun harnessCancellationAndCompletionHaveOneAtomicWinner() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(100) { index ->
                val gate = TestOperationGate()
                val id = "run-$index"
                assertTrue(gate.tryStartExecution(HarnessReplayIdentity(id, "case", null)))
                val start = CountDownLatch(1)
                val cancel = executor.submit<HarnessCancelResult> {
                    start.await()
                    gate.cancelHarnessExecution(id).result
                }
                val completion = executor.submit<Boolean> {
                    start.await()
                    gate.beginCompletion()
                }
                start.countDown()
                val cancelled = cancel.get(5, TimeUnit.SECONDS)
                val completed = completion.get(5, TimeUnit.SECONDS)
                assertEquals(cancelled == HarnessCancelResult.ACCEPTED, !completed)
                if (cancelled != HarnessCancelResult.ACCEPTED) assertEquals(HarnessCancelResult.NO_ACTIVE_RUN, cancelled)
                gate.finishExecution(HarnessReplayOutcome(if (completed) "passed" else "aborted"))
                assertEquals(if (completed) "passed" else "cancelled", gate.harnessReplaySnapshot()?.state)
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun harnessCancellationIsBoundToTheExactRunAndCannotAffectLaterRuns() {
        val gate = TestOperationGate()
        val first = HarnessReplayIdentity("first", "case", "request")
        assertTrue(gate.tryStartExecution(first))
        assertEquals(HarnessCancelResult.RUN_ID_MISMATCH, gate.cancelHarnessExecution("other").result)
        assertFalse(gate.isCancellationRequested())
        assertEquals(HarnessCancelResult.ACCEPTED, gate.cancelHarnessExecution("first").result)
        val job = Job()
        gate.attachExecution(job)
        assertTrue(job.isCancelled)
        assertEquals(HarnessCancelResult.NO_ACTIVE_RUN, gate.cancelHarnessExecution("first").result)
        gate.finishExecution(HarnessReplayOutcome("aborted", wasCancelled = true))
        assertEquals("cancelled", gate.harnessReplaySnapshot()?.state)

        assertTrue(gate.tryStartExecution())
        assertEquals(HarnessCancelResult.NO_ACTIVE_RUN, gate.cancelHarnessExecution("first").result)
        assertFalse(gate.isCancellationRequested())
        gate.finishExecution()
        assertEquals("cancelled", gate.harnessReplaySnapshot()?.state)
        assertTrue(gate.tryStartExecution(HarnessReplayIdentity("second", "next", null)))
        assertEquals(HarnessCancelResult.RUN_ID_MISMATCH, gate.cancelHarnessExecution("first").result)
        assertTrue(gate.beginCompletion())
        assertEquals(HarnessCancelResult.NO_ACTIVE_RUN, gate.cancelHarnessExecution("second").result)
        gate.finishExecution(HarnessReplayOutcome("passed", 1, 1, 0))
        assertEquals("passed", gate.harnessReplaySnapshot()?.state)
    }

    @Test fun normalCancellationUpdatesHarnessStateAndFailedPreparationIsTerminal() {
        val gate = TestOperationGate()
        assertTrue(gate.tryStartExecution(HarnessReplayIdentity("one", "case", null)))
        assertTrue(gate.cancelExecution())
        assertEquals("cancel_requested", gate.harnessReplaySnapshot()?.state)
        gate.finishExecution(HarnessReplayOutcome(null))
        assertEquals("cancelled", gate.harnessReplaySnapshot()?.state)
        assertTrue(gate.tryStartExecution(HarnessReplayIdentity("two", "case", null)))
        gate.finishExecution(HarnessReplayOutcome(null))
        assertEquals("failed", gate.harnessReplaySnapshot()?.state)
    }
    @Test fun historyDeletionAndReplayCannotOverlap() {
        val gate = TestOperationGate()
        assertTrue(gate.tryStartExecution())
        assertFalse(gate.tryStartHistoryDeletion())
        gate.finishExecution()
        assertTrue(gate.tryStartHistoryDeletion())
        assertFalse(gate.tryStartHistoryDeletion())
        assertFalse(gate.tryStartExecution())
        gate.finishHistoryDeletion()
        assertTrue(gate.tryStartExecution())
        gate.finishExecution()
    }

    @Test fun liveControlHasSeparateOwnershipAndExcludesRecordingAndReplay() {
        val gate = TestOperationGate()
        assertTrue(gate.tryStartLiveControl())
        assertFalse(gate.tryStartRecording())
        assertFalse(gate.tryStartExecution())
        gate.finishRecording()
        assertTrue(gate.isLiveControlActive())
        assertFalse(gate.tryStartLiveControl())
        gate.finishLiveControl()
        assertTrue(gate.tryStartRecording())
        assertFalse(gate.tryStartLiveControl())
        gate.finishRecording()
        assertTrue(gate.tryStartExecution())
        assertFalse(gate.tryStartLiveControl())
        gate.finishExecution()
        assertTrue(gate.tryStartLiveControl())
        gate.finishLiveControl()
    }

    @Test
    fun recordingAndExecutionAreMutuallyExclusive() {
        val gate = TestOperationGate()

        assertTrue(gate.tryStartRecording())
        assertFalse(gate.tryStartExecution())
        assertFalse(gate.tryStartRecording())

        gate.finishRecording()
        assertTrue(gate.tryStartExecution())
        assertFalse(gate.tryStartRecording())

        gate.finishExecution()
        assertTrue(gate.tryStartRecording())
    }

    @Test
    fun concurrentExecutionsAreRejected() {
        val gate = TestOperationGate()

        assertTrue(gate.tryStartExecution())
        assertFalse(gate.tryStartExecution())
        assertTrue(gate.hasActiveExecution())
        gate.finishExecution()
        assertFalse(gate.hasActiveExecution())
    }

    @Test
    fun cancellationBeforeJobAttachmentCancelsOnlyTheActiveExecution() {
        val gate = TestOperationGate()
        assertFalse(gate.cancelExecution())
        assertTrue(gate.tryStartExecution())
        assertTrue(gate.cancelExecution())
        val job = Job()
        gate.attachExecution(job)
        assertTrue(job.isCancelled)
        gate.finishExecution()
        assertFalse(gate.cancelExecution())
        assertTrue(gate.tryStartExecution())
        val nextJob = Job()
        gate.attachExecution(nextJob)
        assertTrue(nextJob.isActive)
        gate.finishExecution()
    }

    @Test
    fun completionAndCancellationAreExclusive() {
        val gate = TestOperationGate()
        assertTrue(gate.tryStartExecution())
        assertTrue(gate.beginCompletion())
        assertFalse(gate.cancelExecution())
        gate.finishExecution()

        assertTrue(gate.tryStartExecution())
        assertTrue(gate.cancelExecution())
        assertFalse(gate.beginCompletion())
        gate.finishExecution()
    }
}
