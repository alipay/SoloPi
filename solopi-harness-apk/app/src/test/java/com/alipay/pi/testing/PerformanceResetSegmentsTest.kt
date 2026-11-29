package com.alipay.pi.testing

import com.alipay.pi.data.db.PerformanceResetEventEntity
import com.alipay.pi.data.model.PerformanceSnapshot
import org.junit.Assert.*
import org.junit.Test

class PerformanceResetSegmentsTest {
    private fun sample(id: Long, time: Long, metric: String? = "Battery") = PerformanceSnapshot(timestampMs = time, sampleId = id, metricKey = metric)
    private fun reset(id: Long, after: Long, metric: String = "Battery") =
        PerformanceResetEventEntity(id = id, sessionId = "test", metric = metric, afterSampleId = after, requestedAtMs = 1)

    @Test fun usesCommittedOrderInsteadOfWallClockAndPreservesMetricBoundaries() {
        val samples = listOf(sample(3, 10), sample(1, 30), sample(2, 20, "Network"), sample(4, 40))
        val result = requireNotNull(PerformanceResetSegments.split(samples, listOf(reset(2, 2), reset(1, 1, "Network")), "Battery"))
        assertEquals(listOf(1L, 3L, 4L), result.map { it.sample.sampleId })
        assertEquals(listOf(0, 1, 1), result.map { it.epoch })
        assertEquals(listOf(false, true, false), result.map { it.beginsEpoch })
    }

    @Test fun repeatedBoundariesAndZeroSampleBoundaryRemainExplicit() {
        val points = requireNotNull(PerformanceResetSegments.split(listOf(sample(1, 1), sample(2, 2)), listOf(reset(1, 0), reset(2, 0), reset(3, 1)), "Battery"))
        assertEquals(listOf(2, 3), points.map { it.epoch })
        assertEquals(listOf(true, true), points.map { it.beginsEpoch })
    }

    @Test fun rejectsAmbiguousSampleOrderWhenResetsExistAndKeepsOldHistoryWithoutResets() {
        val old = listOf(PerformanceSnapshot(timestampMs = 2), PerformanceSnapshot(timestampMs = 1))
        assertNull(PerformanceResetSegments.split(old, listOf(reset(1, 0)), "Battery"))
        assertEquals(listOf(1L, 2L), requireNotNull(PerformanceResetSegments.split(old, emptyList(), "Battery")).map { it.sample.timestampMs })
        assertNull(PerformanceResetSegments.split(listOf(sample(1, 1), sample(1, 2)), listOf(reset(1, 0)), "Battery"))
    }

    @Test fun averagesRestartAfterResetAndIgnoreMissingOrNonFiniteValues() {
        val samples = listOf(sample(1, 1).copy(batteryCurrentMa = 10f), sample(2, 2).copy(batteryCurrentMa = 20f),
            sample(3, 3).copy(batteryCurrentMa = Float.NaN), sample(4, 4).copy(batteryCurrentMa = 50f),
            sample(5, 5).copy(batteryCurrentMa = 70f))
        val points = requireNotNull(PerformanceResetSegments.split(samples, listOf(reset(1, 2)), "Battery"))
        assertEquals(listOf(10.0, 15.0, null, 50.0, 60.0), PerformanceResetSegments.averages(points) { it.batteryCurrentMa }.map { it.value })
    }

    @Test fun counterDropStaysUnavailableUntilAnExplicitReset() {
        val samples = listOf(100L, 120L, 90L, 110L, 115L).mapIndexed { i, value ->
            sample(i + 1L, i + 1L, "Network").copy(deviceRxBytes = value)
        }
        val points = requireNotNull(PerformanceResetSegments.split(samples, listOf(reset(1, 4, "Network")), "Network"))
        assertEquals(listOf(0.0, 20.0, null, null, 0.0), PerformanceResetSegments.cumulativeBytes(points) { it.deviceRxBytes }.map { it.value })
    }

    @Test fun missingCounterAfterBaselineStaysUnavailableUntilReset() {
        val samples = listOf(null, 100L, null, 150L, 170L).mapIndexed { i, value ->
            sample(i + 1L, i + 1L, "Network").copy(deviceRxBytes = value)
        }
        val points = requireNotNull(PerformanceResetSegments.split(samples, listOf(reset(1, 4, "Network")), "Network"))
        assertEquals(listOf(null, 0.0, null, null, 0.0), PerformanceResetSegments.cumulativeBytes(points) { it.deviceRxBytes }.map { it.value })
        val process = PerformanceResetSegments.cumulativeFloats(points) { it.deviceRxBytes?.toFloat() }
        assertEquals(listOf(null, 0.0, null, null, 0.0), process.map { it.value })
    }
}
