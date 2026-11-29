package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class PerformanceLiveResetStatsTest {
    @Test fun resetChangesOnlyRequestedMetricAndWaitsForFreshSample() {
        val stats = PerformanceLiveResetStats()
        fun sample(rx: Long, current: Float) = PerformanceCollector.Snapshot(timestampMs = 1,
            deviceRxBytes = rx, deviceTxBytes = rx, appUidRxBytes = rx, appUidTxBytes = rx,
            batteryCurrentMa = current, batteryPowerMw = current * 2)
        stats.update(sample(100, -10f), setOf("Network", "Battery"))
        stats.update(sample(120, -20f), setOf("Network", "Battery"))
        assertEquals(20L, stats.deviceRxBytes)
        assertEquals(-15.0, requireNotNull(stats.averageCurrentMa), 0.0)
        stats.reset("Battery")
        assertNull(stats.averageCurrentMa)
        assertEquals(20L, stats.deviceRxBytes)
        stats.update(sample(130, -30f), setOf("Network", "Battery"))
        assertEquals(-30.0, requireNotNull(stats.averageCurrentMa), 0.0)
        stats.reset("Network")
        assertNull(stats.deviceRxBytes)
        stats.update(sample(140, -40f), setOf("Network", "Battery"))
        assertEquals(0L, stats.deviceRxBytes)
        assertEquals(-35.0, requireNotNull(stats.averageCurrentMa), 0.0)
    }

    @Test fun counterRollbackCannotPretendToBeValidUntilReset() {
        val stats = PerformanceLiveResetStats()
        fun update(rx: Long?) = stats.update(PerformanceCollector.Snapshot(timestampMs = 1, deviceRxBytes = rx), setOf("Network"))
        update(100); update(110)
        assertEquals(10L, stats.deviceRxBytes)
        update(90); update(120)
        assertNull(stats.deviceRxBytes)
        stats.reset("Network")
        update(130)
        assertEquals(0L, stats.deviceRxBytes)
    }

    @Test fun missingValueAfterBaselineDoesNotResumeIncompleteTotal() {
        val stats = PerformanceLiveResetStats()
        fun update(rx: Long?) = stats.update(PerformanceCollector.Snapshot(timestampMs = 1, deviceRxBytes = rx), setOf("Network"))
        update(null); update(100); update(120)
        assertEquals(20L, stats.deviceRxBytes)
        update(null); update(150)
        assertNull(stats.deviceRxBytes)
        stats.reset("Network")
        update(null); update(160)
        assertEquals(0L, stats.deviceRxBytes)
    }
}
