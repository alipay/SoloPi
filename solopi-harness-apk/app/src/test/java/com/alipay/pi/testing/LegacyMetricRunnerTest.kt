package com.alipay.pi.testing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LegacyMetricRunnerTest {
    @Test
    fun firstSampleWaitsForInitialTick() = runBlocking {
        val sampled = CompletableDeferred<Long>()
        val start = System.nanoTime() / 1_000_000
        val runner = launch {
            runLegacyMetricSampling(setOf("CPU"), LegacyMetricSchedule(mapOf("CPU" to 1L)),
                { System.nanoTime() / 1_000_000 }, 150L) {
                sampled.complete(System.nanoTime() / 1_000_000)
            }
        }
        try {
            val elapsed = withTimeout(5_000) { sampled.await() } - start
            assertTrue("First sample was early: ${elapsed}ms", elapsed >= 150L)
        } finally {
            runner.cancelAndJoin()
        }
    }

    @Test
    fun samplingFailureCancelsOtherMetricsAndStopsSchedule() = runBlocking {
        val otherStarted = CompletableDeferred<Unit>()
        val otherStopped = CompletableDeferred<Unit>()
        val schedule = LegacyMetricSchedule(mapOf("other" to 1L, "failing" to 1L))
        try {
            withTimeout(5_000) {
                runLegacyMetricSampling(setOf("other", "failing"), schedule, { System.nanoTime() / 1_000_000 }, 10L) { metric ->
                    if (metric == "other") {
                        otherStarted.complete(Unit)
                        try { awaitCancellation() } finally { otherStopped.complete(Unit) }
                    } else {
                        otherStarted.await()
                        throw IllegalStateException("sample failed")
                    }
                }
            }
            fail("sampling failure must propagate")
        } catch (error: IllegalStateException) {
            assertEquals("sample failed", error.message)
        }
        assertTrue(otherStopped.isCompleted)
        assertTrue(!schedule.tryStart("other", Long.MAX_VALUE))
    }

    @Test
    fun blockedMetricDoesNotPreventAnotherAndCancellationStopsBoth() = runBlocking {
        val slowStarted = CompletableDeferred<Unit>()
        val fastRepeated = CompletableDeferred<Unit>()
        val slowStopped = CompletableDeferred<Unit>()
        var fastCount = 0
        var slowCount = 0
        val schedule = LegacyMetricSchedule(mapOf("slow" to 1L, "fast" to 1L))
        val runner = launch {
            runLegacyMetricSampling(setOf("slow", "fast"), schedule, { System.nanoTime() / 1_000_000 }, 10L) { metric ->
                if (metric == "slow") {
                    slowCount++
                    slowStarted.complete(Unit)
                    try { awaitCancellation() } finally { slowStopped.complete(Unit) }
                } else {
                    fastCount++
                    if (fastCount >= 2) fastRepeated.complete(Unit)
                }
            }
        }
        withTimeout(5_000) { slowStarted.await(); fastRepeated.await() }
        runner.cancelAndJoin()
        assertTrue(slowStopped.isCompleted)
        assertEquals(1, slowCount)
        assertTrue(fastCount >= 2)
        assertTrue(!schedule.tryStart("fast", Long.MAX_VALUE))
    }
}
