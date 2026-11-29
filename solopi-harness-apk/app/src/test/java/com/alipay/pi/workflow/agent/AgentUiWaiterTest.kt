package com.alipay.pi.workflow.agent

import com.alipay.pi.service.accessibility.AccessibilityUiEventClock
import com.alipay.pi.service.accessibility.AccessibilityUiEventClock.Snapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AgentUiWaiterTest {
    private class Fixture {
        var now = 0L
        var reads = 0
        val waiter = AgentUiWaiter<String>({ now }, { now += it })
        fun sample(value: String, sequence: Long = 0, eventMs: Long = -1_000, available: Boolean = true) =
            AgentUiSample(value, value, Snapshot(sequence, eventMs, available), Snapshot(sequence, eventMs, available))
    }

    @Test fun freshPageRequiresQuietEventsAndTwoMatchingSamples() = runBlocking {
        val f = Fixture()
        val stable = f.waiter.await(1_000, null, { true }) { f.reads++; f.sample("page") }
        assertEquals("page", stable.value); assertEquals(200, stable.elapsedMs); assertEquals(3, stable.samples)
        assertTrue(stable.settled); assertFalse(stable.timedOut)
    }

    @Test fun eventDuringCaptureAndLaterEventResetTheQuietPeriod() = runBlocking {
        val f = Fixture()
        val stable = f.waiter.await(1_000, null, { true }) {
            f.reads++
            when (f.now) {
                0L -> AgentUiSample("page", "page", Snapshot(0, 0, true), Snapshot(1, 0, true))
                100L -> f.sample("page", 1, 0)
                else -> f.sample("page", 2, 200)
            }
        }
        assertEquals(400, stable.elapsedMs); assertTrue(stable.settled)
    }

    @Test fun stableNoOpTimesOutWithoutGraceButUnstableTransitionUsesGrace() = runBlocking {
        val noOp = Fixture()
        val same = noOp.waiter.awaitWithGrace(3_000, 5_000, "page", { true }) { noOp.sample("page") }
        assertEquals(3_000, same.elapsedMs); assertEquals("page", same.value)
        assertTrue(same.timedOut); assertFalse(same.settled)
        val transition = Fixture()
        val result = transition.waiter.awaitWithGrace(3_000, 5_000, "before", { true }) {
            transition.sample(if (transition.now < 3_500) "loading-${transition.now}" else "ready")
        }
        assertEquals(3_700, result.elapsedMs); assertEquals("ready", result.value); assertTrue(result.settled)
    }

    @Test fun unavailableSourceCannotCertifyAndCancellationAfterReadReturnsNoPage() = runBlocking {
        val missing = Fixture()
        val unavailable = missing.waiter.await(500, null, { true }) { missing.sample("page", available = false) }
        assertNull(unavailable.value); assertTrue(unavailable.timedOut)
        val cancelled = Fixture()
        val result = cancelled.waiter.await(1_000, null, { cancelled.reads < 1 }) {
            cancelled.reads++; cancelled.sample("page")
        }
        assertTrue(result.cancelled); assertNull(result.value); assertEquals(1, result.samples)
    }

    @Test fun oldServiceCannotInvalidateNewEventSource() {
        val old = Any(); val current = Any()
        try {
            AccessibilityUiEventClock.connected(old)
            val first = AccessibilityUiEventClock.snapshot()
            AccessibilityUiEventClock.connected(current)
            AccessibilityUiEventClock.disconnected(old)
            AccessibilityUiEventClock.changed(old)
            val replacement = AccessibilityUiEventClock.snapshot()
            assertTrue(replacement.available); assertEquals(first.sequence + 1, replacement.sequence)
            AccessibilityUiEventClock.changed(current)
            assertEquals(replacement.sequence + 1, AccessibilityUiEventClock.snapshot().sequence)
        } finally { AccessibilityUiEventClock.disconnected(current) }
    }
}
