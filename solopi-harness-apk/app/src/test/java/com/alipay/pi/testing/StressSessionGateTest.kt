package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StressSessionGateTest {
    @Test fun onlyOneConcurrentCallerCanReserve() {
        val gate = StressSessionGate()
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val go = CountDownLatch(1)
        try {
            val results = (1..8).map { pool.submit<StressSessionGate.Lease?> { ready.countDown(); go.await(); gate.reserve("s$it") } }
            assertTrue(ready.await(5, TimeUnit.SECONDS)); go.countDown()
            assertEquals(1, results.count { it.get(5, TimeUnit.SECONDS) != null })
        } finally { go.countDown(); pool.shutdownNow() }
    }

    @Test fun wrongSessionAndOldGenerationCannotStopOrReleaseNewOwner() {
        val gate = StressSessionGate()
        val first = gate.reserve("first")!!
        assertNull(gate.requestStop("other"))
        assertTrue(gate.canStart(first.generation))
        assertEquals(first, gate.requestStop("first"))
        assertNull(gate.requestStop("first"))
        assertFalse(gate.canStart(first.generation))
        gate.release(first.generation)
        val second = gate.reserve("second")!!
        gate.release(first.generation)
        gate.undoStop(first.generation)
        assertEquals(second, gate.current())
        assertNull(gate.requestStop("first"))
        assertTrue(gate.canStart(second.generation))
    }
}
