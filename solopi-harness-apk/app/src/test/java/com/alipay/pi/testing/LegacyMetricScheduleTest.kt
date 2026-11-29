package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyMetricScheduleTest {
    @Test
    fun slowMetricDoesNotBlockOtherMetricsOrReenter() {
        val schedule = LegacyMetricSchedule(mapOf("slow" to 20L, "fast" to 20L))
        assertTrue(schedule.tryStart("slow", 0))
        assertTrue(schedule.tryStart("fast", 500))
        assertFalse(schedule.tryStart("slow", 500))
        schedule.finish("fast", 10)
        assertTrue(schedule.tryStart("fast", 1000))
    }

    @Test
    fun slowCallsRaiseIntervalAndTwoShortCallsRestoreIt() {
        val schedule = LegacyMetricSchedule(mapOf("metric" to 100L))
        assertTrue(schedule.tryStart("metric", 0))
        schedule.finish("metric", 1200)
        assertFalse(schedule.tryStart("metric", 1000))
        assertTrue(schedule.tryStart("metric", 1500))
        schedule.finish("metric", 100)
        assertTrue(schedule.tryStart("metric", 3000))
        schedule.finish("metric", 100)
        assertTrue(schedule.tryStart("metric", 3100))
    }

    @Test
    fun stopAndUnknownMetricsCannotStart() {
        val schedule = LegacyMetricSchedule(mapOf("CPU" to 20L))
        assertFalse(schedule.tryStart("unknown", 0))
        assertTrue(schedule.tryStart("CPU", 0))
        schedule.stop()
        schedule.finish("CPU", 1)
        assertFalse(schedule.tryStart("CPU", 1000))
    }

    @Test
    fun memoryCadenceChangesAtAndroidTen() {
        assertTrue(LegacyMetricSchedule.intervals(28).getValue("Memory") == 10L)
        assertTrue(LegacyMetricSchedule.intervals(29).getValue("Memory") == 1000L)
    }
}
