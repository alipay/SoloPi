package com.alipay.pi.testing

import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalGestureReplayTest {
    @Test fun waitStopsAtNextWaypointOrEnd() {
        assertEquals(16L, LocalGestureReplay.pauseUntilNextDeadline(100, 20))
        assertEquals(7L, LocalGestureReplay.pauseUntilNextDeadline(25, 18))
        assertEquals(0L, LocalGestureReplay.pauseUntilNextDeadline(25, 25))
        assertEquals(0L, LocalGestureReplay.pauseUntilNextDeadline(25, 40))
    }

    @Test fun legacyWaypointsUseEventTimeAndExistingTolerance() {
        org.junit.Assert.assertTrue(LocalGestureReplay.legacyWaypointOnTime(50, 3, 1, 50))
        org.junit.Assert.assertFalse(LocalGestureReplay.legacyWaypointOnTime(50, 3, 1, 51))
        org.junit.Assert.assertTrue(LocalGestureReplay.legacyWaypointOnTime(1_000, 3, 1, 504))
        org.junit.Assert.assertTrue(LocalGestureReplay.legacyWaypointOnTime(1_000, 3, 1, 750))
        org.junit.Assert.assertFalse(LocalGestureReplay.legacyWaypointOnTime(1_000, 3, 1, 751))
    }

    @Test fun motionRepliesRequireExactSequenceAndMonotonicDeviceTime() {
        assertEquals(1234L, LocalGestureReplay.parseMotionReply("OK 2 1234", 2, 1200, 1300))
        assertEquals(1200L, LocalGestureReplay.parseMotionReply("OK 2 1200", 2, 1200, 1300))
        for (reply in listOf("OK 1 1234", "OK 2 1199", "OK 2 1301", "OK 2 -1", "OK 2 NaN", "OK 2 1234 extra", "OK 2", "OK 2 99999999999999999999")) {
            assertNull(reply, LocalGestureReplay.parseMotionReply(reply, 2, 1200, 1300))
        }
    }

    @Test fun timedInterpolationPreservesPauseAndUnequalMovement() {
        val points = listOf(ScreenPoint(0, 0), ScreenPoint(100, 0), ScreenPoint(100, 0), ScreenPoint(200, 0))
        val offsets = listOf(0L, 100L, 600L, 1000L)
        org.junit.Assert.assertTrue(LocalGestureReplay.validOffsets(offsets, points.size, 1000))
        assertEquals(ScreenPoint(50, 0), LocalGestureReplay.pointAtOffsets(points, offsets, 50))
        assertEquals(ScreenPoint(100, 0), LocalGestureReplay.pointAtOffsets(points, offsets, 400))
        assertEquals(ScreenPoint(150, 0), LocalGestureReplay.pointAtOffsets(points, offsets, 800))
        org.junit.Assert.assertFalse(LocalGestureReplay.validOffsets(listOf(0, 100, 100, 1000), 4, 1000))
        org.junit.Assert.assertFalse(LocalGestureReplay.validOffsets(listOf(0, 100, 600, 999), 4, 1000))
    }
    @Test fun `legacy short gestures reject substantial timing overruns`() {
        org.junit.Assert.assertTrue(LocalGestureReplay.timingWithinTolerance(50, 75, true))
        org.junit.Assert.assertFalse(LocalGestureReplay.timingWithinTolerance(50, 110, true))
        org.junit.Assert.assertTrue(LocalGestureReplay.timingWithinTolerance(50, 110, false))
        org.junit.Assert.assertTrue(LocalGestureReplay.timingWithinTolerance(1000, 1250, true))
        org.junit.Assert.assertFalse(LocalGestureReplay.timingWithinTolerance(1000, 1251, true))
    }
    @Test fun `foreground selection rejects ambiguity and ignores other task entries`() {
        val output = """
            mResumedActivity: ActivityRecord{abc u0 com.example.app/.MainActivity t7}
            ResumedActivity: ActivityRecord{abc u0 com.example.app/.MainActivity t7}
            Hist #0: ActivityRecord{def u0 com.other.app/.Other t2}
        """.trimIndent()
        assertEquals("com.example.app", LocalGestureReplay.foregroundPackage(output))
        assertNull(LocalGestureReplay.foregroundPackage(output + "\ntopResumedActivity=ActivityRecord{def u0 com.other.app/.Other t2}"))
        assertNull(LocalGestureReplay.foregroundPackage("no resumed activity"))
    }

    @Test fun `interpolation follows entire path at constant distance`() {
        val points = listOf(ScreenPoint(0, 0), ScreenPoint(100, 0), ScreenPoint(100, 200))
        assertEquals(ScreenPoint(0, 0), LocalGestureReplay.pointAt(points, 0.0))
        assertEquals(ScreenPoint(75, 0), LocalGestureReplay.pointAt(points, 0.25))
        assertEquals(ScreenPoint(100, 50), LocalGestureReplay.pointAt(points, 0.5))
        assertEquals(ScreenPoint(100, 200), LocalGestureReplay.pointAt(points, 1.0))
        assertEquals(listOf(0.0, 1.0 / 3.0, 1.0), LocalGestureReplay.waypointFractions(points))
        assertEquals(ScreenPoint(3, 4), LocalGestureReplay.pointAt(listOf(ScreenPoint(3, 4), ScreenPoint(3, 4)), 0.7))
    }

    @Test fun `legacy interpolation spends equal time on unequal segments and stationary segments`() {
        val points = listOf(ScreenPoint(0, 0), ScreenPoint(100, 0), ScreenPoint(100, 200))
        assertEquals(listOf(0.0, 0.5, 1.0), LocalGestureReplay.waypointFractions(points, true))
        assertEquals(ScreenPoint(50, 0), LocalGestureReplay.pointAt(points, 0.25, true))
        assertEquals(ScreenPoint(100, 0), LocalGestureReplay.pointAt(points, 0.5, true))
        assertEquals(ScreenPoint(100, 100), LocalGestureReplay.pointAt(points, 0.75, true))
        assertEquals(ScreenPoint(100, 200), LocalGestureReplay.pointAt(points, 1.0, true))
        val pause = listOf(ScreenPoint(0, 0), ScreenPoint(0, 0), ScreenPoint(100, 0))
        assertEquals(ScreenPoint(0, 0), LocalGestureReplay.pointAt(pause, 0.25, true))
        assertEquals(ScreenPoint(50, 0), LocalGestureReplay.pointAt(pause, 0.75, true))
    }
}
