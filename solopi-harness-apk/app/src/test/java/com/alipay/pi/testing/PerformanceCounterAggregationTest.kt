package com.alipay.pi.testing

import com.alipay.pi.data.model.PerformanceSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PerformanceCounterAggregationTest {
    private fun frame(time: Long, janky: Int?, total: Int?) =
        PerformanceSnapshot(timestampMs = time, jankyFrames = janky, totalFrames = total)

    @Test
    fun `adds increases within reports without adding cumulative baselines`() {
        val first = listOf(frame(1, 100, 1000), frame(2, 103, 1010), frame(3, 107, 1020))
        val second = listOf(frame(4, 500, 5000), frame(5, 502, 5010))
        assertEquals(9L, PerformanceCounterAggregation.observedJankyIncreases(listOf(first, second)))
    }

    @Test
    fun `skips missing reset inconsistent and out of order intervals`() {
        val samples = listOf(
            frame(1, 10, 100), frame(2, null, null), frame(3, 20, 200),
            frame(4, 2, 10), frame(5, 4, 11), frame(4, 5, 20),
            frame(6, 6, 25), frame(7, 8, 30)
        )
        assertEquals(3L, PerformanceCounterAggregation.observedJankyIncreases(listOf(samples)))
    }

    @Test
    fun `unavailable without comparable pair but zero increase is valid`() {
        assertNull(PerformanceCounterAggregation.observedJankyIncreases(listOf(listOf(frame(1, 2, 3)))))
        assertNull(PerformanceCounterAggregation.observedJankyIncreases(listOf(listOf(frame(1, 5, 3), frame(2, 1, 2)))))
        assertEquals(0L, PerformanceCounterAggregation.observedJankyIncreases(listOf(listOf(frame(1, 2, 3), frame(2, 2, 4)))))
    }
}
