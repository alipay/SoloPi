package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BatchGestureSubmissionGateTest {
    @Test fun cancellationBeforeSubmissionPreventsNewInput() {
        val releases = AtomicInteger()
        val gate = BatchGestureSubmissionGate { releases.incrementAndGet(); true }
        assertTrue(gate.cancel())
        assertFalse(gate.submit { fail("input sent after cancellation"); true })
        var reply = ""
        gate.finish(true) { reply = it }
        assertEquals("ERROR released", reply)
        assertEquals(2, releases.get())
    }

    @Test fun cancellationWaitsForInFlightSubmissionThenStopsNewInput() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val cancelStarted = CountDownLatch(1)
        val calls = AtomicInteger()
        val gate = BatchGestureSubmissionGate { true }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val input = pool.submit<Boolean> { gate.submit { entered.countDown(); unblock.await(2, TimeUnit.SECONDS); calls.incrementAndGet(); true } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val cancel = pool.submit<Boolean> { cancelStarted.countDown(); gate.cancel() }
            assertTrue(cancelStarted.await(2, TimeUnit.SECONDS))
            unblock.countDown()
            assertTrue(input.get(2, TimeUnit.SECONDS))
            assertTrue(cancel.get(2, TimeUnit.SECONDS))
            assertFalse(gate.submit { calls.incrementAndGet(); true })
            assertEquals(1, calls.get())
        } finally { unblock.countDown(); pool.shutdownNow() }
    }

    @Test fun releaseFailureCannotProduceSuccessOrConfirmedFailure() {
        for (release in listOf<() -> Boolean>({ false }, { throw IllegalStateException("release failed") })) {
            val gate = BatchGestureSubmissionGate(release)
            assertFalse(gate.cancel())
            var reply = ""
            gate.finish(true) { reply = it }
            assertEquals("ERROR unconfirmed", reply)
            assertFalse(gate.submit { fail("input sent after failed release"); true })
        }
    }
}
