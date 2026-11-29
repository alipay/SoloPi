package com.alipay.pi.testing

import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint
import org.junit.Assert.*
import org.junit.Test

class LocalGestureScheduleTest {
    @Test fun `keeps exact turn times and interpolates each segment`() {
        val points = listOf(ScreenPoint(10, 20), ScreenPoint(10, 120), ScreenPoint(210, 120))
        val samples = requireNotNull(LocalGestureSchedule.legacy(points, 50, 300, 300))
        assertEquals(listOf(0L, 16L, 24L, 25L, 32L, 48L, 50L), samples.map { it.offsetMs })
        assertEquals(points[1], samples.single { it.offsetMs == 24L }.point)
        assertEquals(points[1], samples.single { it.offsetMs == 25L }.point)
        assertEquals(points.last(), samples.last().point)
        assertEquals(ScreenPoint(66, 120), samples.single { it.offsetMs == 32L }.point)
    }

    @Test fun `rejects out of bounds and indistinguishable waypoint times`() {
        assertNull(LocalGestureSchedule.legacy(listOf(ScreenPoint(0, 0), ScreenPoint(100, 0)), 25, 100, 100))
        assertNull(LocalGestureSchedule.legacy(listOf(ScreenPoint(0, 0), ScreenPoint(1, 0), ScreenPoint(2, 0)), 1, 100, 100))
    }

    @Test fun `preserves a stationary segment and bounds long schedules`() {
        val points = listOf(ScreenPoint(5, 5), ScreenPoint(5, 5), ScreenPoint(25, 5))
        val samples = requireNotNull(LocalGestureSchedule.legacy(points, 30_000, 100, 100))
        assertEquals(points.first(), samples.single { it.offsetMs == 15_000L }.point)
        assertEquals(30_000L, samples.last().offsetMs)
        assertTrue(samples.size <= 2_132)
    }

    @Test fun `interpolation respects rounded waypoint times`() {
        val points = listOf(ScreenPoint(0, 0), ScreenPoint(0, 33), ScreenPoint(33, 33), ScreenPoint(33, 66))
        val samples = requireNotNull(LocalGestureSchedule.legacy(points, 50, 100, 100))
        assertEquals(points[1], samples.single { it.offsetMs == 16L }.point)
        assertEquals(points[1], samples.single { it.offsetMs == 17L }.point)
        assertEquals(points[2], samples.single { it.offsetMs == 32L }.point)
    }

    @Test fun `turn stops stay bounded and straight paths keep their original samples`() {
        val straight = requireNotNull(LocalGestureSchedule.legacy(listOf(ScreenPoint(0, 0), ScreenPoint(10, 0), ScreenPoint(20, 0)), 50, 300, 300))
        assertFalse(straight.any { it.offsetMs == 24L })
        val points = (0 until 1024).map { ScreenPoint(it, if (it % 2 == 0) 1 else 2) }
        val schedule = requireNotNull(LocalGestureSchedule.legacy(points, 30_000, 1200, 300))
        assertTrue(schedule.size <= 4_096)
        assertTrue(schedule.zipWithNext().all { (a, b) -> a.offsetMs < b.offsetMs })
        assertEquals(points.last(), schedule.last().point)
    }
}
