package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RawTouchParserTest {
    private fun parser(rotation: Int = 0) = RawTouchParser("/dev/input/event3", 10..110, 20..220, 101, 201, rotation)
    private fun line(time: Int, code: String, value: String, type: String = "EV_ABS", device: Int = 3) =
        "[ 1.${time.toString().padStart(6, '0')}] /dev/input/event$device: $type $code $value"

    private fun touch(p: RawTouchParser, x: String = "0000000a", y: String = "00000014"): RawTouchParser.Gesture? {
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_POSITION_X", x))
        p.accept(line(2000, "ABS_MT_POSITION_Y", y))
        p.accept(line(3000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(4000, "ABS_MT_TRACKING_ID", "ffffffff"))
        return p.accept(line(5000, "SYN_REPORT", "00000000", "EV_SYN"))
    }

    @Test fun mapsAxisMinimumAcrossRotations() {
        assertEquals(RawTouchParser.Point(0, 0), touch(parser(0))!!.points.single())
        assertEquals(RawTouchParser.Point(0, 100), touch(parser(1))!!.points.single())
        assertEquals(RawTouchParser.Point(100, 200), touch(parser(2))!!.points.single())
        assertEquals(RawTouchParser.Point(200, 0), touch(parser(3))!!.points.single())
        assertEquals(5L, touch(parser())!!.durationMs)
    }

    @Test fun recordsFrameTimesIncludingAStationaryInterval() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2000, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(line(3000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(100000, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(101000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(501000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(601000, "ABS_MT_POSITION_X", "0000001e"))
        p.accept(line(602000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(603000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val gesture = requireNotNull(p.accept(line(604000, "SYN_REPORT", "00000000", "EV_SYN")))
        val timeline = requireNotNull(gesture.timeline)
        assertEquals(RawTouchTimeline.Sample(0, 0, 0), timeline.first())
        assertTrue(timeline.contains(RawTouchTimeline.Sample(101, 10, 0)))
        assertTrue(timeline.contains(RawTouchTimeline.Sample(501, 10, 0)))
        assertEquals(RawTouchTimeline.Sample(604, 20, 0), timeline.last())
        assertEquals(604L, gesture.durationMs)
    }

    @Test fun discardsTimelineWhenDifferentFramesShareTheSameMillisecond() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(100, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(200, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(line(300, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(400, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(500, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(1000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val gesture = requireNotNull(p.accept(line(2000, "SYN_REPORT", "00000000", "EV_SYN")))
        assertNull(gesture.timeline)
        assertEquals(listOf(RawTouchParser.Point(0, 0), RawTouchParser.Point(10, 0)), gesture.points)
    }

    @Test fun discardsTimelineWhenFirstFrameIsTooLateToInferStart() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2000, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(line(20000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(30000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val gesture = requireNotNull(p.accept(line(31000, "SYN_REPORT", "00000000", "EV_SYN")))
        assertNull(gesture.timeline)
    }

    @Test fun quietInputGapKeepsLastObservedPositionUntilNextMovement() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2000, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(line(3000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(700000, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(701000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(750000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val gesture = requireNotNull(p.accept(line(751000, "SYN_REPORT", "00000000", "EV_SYN")))
        val timeline = requireNotNull(gesture.timeline)
        assertTrue(timeline.contains(RawTouchTimeline.Sample(685, 0, 0)))
        assertTrue(timeline.contains(RawTouchTimeline.Sample(701, 10, 0)))
    }

    @Test fun recordsVerifiedViewportCoordinatesAndRejectsOutsidePoint() {
        val mapper = RawTouchCoordinateMapper(0..1079, 0..1919, 1920, 1080, 1, 30, 1080, 2340, 0, 210, 1080, 1920)
        val p = RawTouchParser("/dev/input/event3", 0..1079, 0..1919, 1080, 1920, 1, mapper)
        assertEquals(RawTouchParser.Point(1496, 780), touch(p, "0000012c", "00000578")!!.points.single())
        assertNull(touch(p, "0000012c", "00000000"))
        assertEquals(1L, p.rejectedGestures)
    }

    @Test fun ignoresOtherDevicesAndRejectsOutOfRange() {
        val p = parser()
        assertNull(p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001", device = 2)))
        assertNull(touch(p, x = "000000ff"))
        assertEquals(RawTouchParser.Point(0, 0), touch(p)!!.points.single())
    }

    @Test fun rejectsMultipleContactsAndRecoversAfterRelease() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_SLOT", "00000001"))
        p.accept(line(2000, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(3000, "ABS_MT_TRACKING_ID", "ffffffff"))
        p.accept(line(4000, "ABS_MT_SLOT", "00000000"))
        p.accept(line(5000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(line(6000, "SYN_REPORT", "00000000", "EV_SYN")))
        assertEquals(RawTouchParser.Point(0, 0), touch(p)!!.points.single())
    }

    @Test fun rejectsDroppedOrMalformedEvents() {
        for (badLine in listOf(line(2500, "SYN_DROPPED", "00000000", "EV_SYN"), "bad /dev/input/event3: data")) {
            val p = parser()
            p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
            p.accept(line(1000, "ABS_MT_POSITION_X", "0000000a"))
            p.accept(line(2000, "ABS_MT_POSITION_Y", "00000014"))
            p.accept(badLine)
            p.accept(line(3000, "ABS_MT_TRACKING_ID", "ffffffff"))
            assertNull(p.accept(line(4000, "SYN_REPORT", "00000000", "EV_SYN")))
        }
    }

    @Test fun droppedFrameTerminatesEvenBetweenContacts() {
        val p = parser()
        assertEquals(RawTouchParser.Point(0, 0), touch(p)!!.points.single())
        p.accept(line(6000, "SYN_DROPPED", "00000000", "EV_SYN"))
        assertTrue(p.lostSynchronization)
        assertNull(touch(p))
    }

    @Test fun rejectedGestureDoesNotLeaveCachedCoordinatesForAnotherContact() {
        val p = parser()
        assertEquals(RawTouchParser.Point(0, 0), touch(p)!!.points.single())
        p.accept(line(10000, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept("bad /dev/input/event3: data")
        p.accept(line(11000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(line(12000, "SYN_REPORT", "00000000", "EV_SYN")))
        p.accept(line(13000, "ABS_MT_TRACKING_ID", "00000003"))
        p.accept(line(14000, "ABS_MT_POSITION_Y", "00000078"))
        p.accept(line(15000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(16000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(line(17000, "SYN_REPORT", "00000000", "EV_SYN")))
        assertEquals(RawTouchParser.Point(0, 0), touch(p)!!.points.single())
    }

    @Test fun parsesSignedAxesAndRejectsNewContactBeforeSync() {
        val signed = RawTouchParser("/dev/input/event3", -100..100, -200..200, 101, 201, 0)
        assertEquals(RawTouchParser.Point(0, 0), touch(signed, "ffffff9c", "ffffff38")!!.points.single())

        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2000, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(line(3000, "ABS_MT_TRACKING_ID", "ffffffff"))
        p.accept(line(4000, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(5000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(line(6000, "SYN_REPORT", "00000000", "EV_SYN")))
    }

    @Test fun parsesSingleDeviceGeteventOutputWithoutDevicePrefix() {
        val p = parser()
        fun event(time: Int, code: String, value: String, type: String = "EV_ABS") =
            line(time, code, value, type).replace("/dev/input/event3: ", "")
        p.accept(event(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(event(1000, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(event(2000, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(event(3000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(event(4000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertEquals(RawTouchParser.Point(0, 0), p.accept(event(5000, "SYN_REPORT", "00000000", "EV_SYN"))!!.points.single())
    }

    @Test fun preservesUnchangedSlotCoordinatesAcrossContacts() {
        val p = parser()
        assertEquals(RawTouchParser.Point(0, 0), touch(p)!!.points.single())
        p.accept(line(10000, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(11000, "ABS_MT_POSITION_Y", "00000078"))
        p.accept(line(12000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(13000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val gesture = p.accept(line(14000, "SYN_REPORT", "00000000", "EV_SYN"))!!
        assertEquals(RawTouchParser.Point(0, 100), gesture.points.single())
    }

    @Test fun acceptsCoordinatesBeforeTrackingIdInSameOrEarlierFrame() {
        for (earlierFrame in listOf(false, true)) {
            val p = parser()
            p.accept(line(0, "ABS_MT_POSITION_X", "0000003c"))
            p.accept(line(1000, "ABS_MT_POSITION_Y", "00000078"))
            if (earlierFrame) p.accept(line(2000, "SYN_REPORT", "00000000", "EV_SYN"))
            p.accept(line(3000, "ABS_MT_TRACKING_ID", "00000001"))
            p.accept(line(4000, "SYN_REPORT", "00000000", "EV_SYN"))
            p.accept(line(5000, "ABS_MT_TRACKING_ID", "ffffffff"))
            val gesture = p.accept(line(6000, "SYN_REPORT", "00000000", "EV_SYN"))
            assertEquals(RawTouchParser.Point(50, 100), gesture!!.points.single())
        }
    }

    @Test fun precontactInvalidOrOtherSlotCoordinateNeverFillsMissingAxis() {
        val p = parser()
        p.accept(line(0, "ABS_MT_POSITION_X", "0000003c"))
        p.accept(line(1000, "ABS_MT_POSITION_X", "000000ff"))
        p.accept(line(2000, "ABS_MT_SLOT", "00000001"))
        p.accept(line(3000, "ABS_MT_POSITION_X", "0000003c"))
        p.accept(line(4000, "ABS_MT_SLOT", "00000000"))
        p.accept(line(5000, "ABS_MT_POSITION_Y", "00000078"))
        p.accept(line(6000, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(7000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(8000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(line(9000, "SYN_REPORT", "00000000", "EV_SYN")))
        assertEquals(1L, p.rejectedGestures)
    }

    @Test fun incompleteFirstContactIsReportedWithoutGuessingCoordinates() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(line(2000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(3000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(line(4000, "SYN_REPORT", "00000000", "EV_SYN")))
        assertEquals(1L, p.rejectedGestures)
    }

    @Test fun missingStartAxisDoesNotProduceTruncatedPathAndObservedAxesSeedNextContact() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1000, "ABS_MT_POSITION_Y", "00000014"))
        p.accept(line(2000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(3000, "ABS_MT_POSITION_X", "0000003c"))
        p.accept(line(4000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(5000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(line(6000, "SYN_REPORT", "00000000", "EV_SYN")))
        assertEquals(1L, p.rejectedGestures)
        p.accept(line(7000, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(8000, "ABS_MT_POSITION_Y", "00000078"))
        p.accept(line(9000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(10000, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertEquals(RawTouchParser.Point(50, 100), p.accept(line(11000, "SYN_REPORT", "00000000", "EV_SYN"))!!.points.single())
    }

    @Test fun boundsSamplesAndPreservesEndpoints() {
        val p = parser()
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_Y", "00000014"))
        for (i in 0..100) {
            p.accept(line(i * 1000 + 2, "ABS_MT_POSITION_X", (10 + i).toString(16).padStart(8, '0')))
            p.accept(line(i * 1000 + 3, "SYN_REPORT", "00000000", "EV_SYN"))
        }
        p.accept(line(102000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val result = p.accept(line(103000, "SYN_REPORT", "00000000", "EV_SYN"))!!
        assert(result.points.size <= 32)
        assertEquals(RawTouchParser.Point(0, 0), result.points.first())
        assertEquals(RawTouchParser.Point(100, 0), result.points.last())
    }

    @Test fun discardedExcursionStillRejectsCoveredWindowAndDoesNotLeakToNextGesture() {
        val p = RawTouchParser("/dev/input/event3", 0..100, 0..100, 101, 101, 0)
        fun hex(value: Int) = value.toString(16).padStart(8, '0')
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", hex(10)))
        p.accept(line(2, "ABS_MT_POSITION_Y", hex(50)))
        p.accept(line(3, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(500, "ABS_MT_POSITION_X", hex(11)))
        p.accept(line(501, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(1000, "ABS_MT_POSITION_X", hex(90)))
        p.accept(line(1001, "SYN_REPORT", "00000000", "EV_SYN"))
        for (i in 0 until 40) {
            p.accept(line(2000 + i * 1000, "ABS_MT_POSITION_X", hex(10 + i % 25)))
            p.accept(line(2001 + i * 1000, "SYN_REPORT", "00000000", "EV_SYN"))
        }
        p.accept(line(43000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val gesture = p.accept(line(44000, "SYN_REPORT", "00000000", "EV_SYN"))!!
        val target = RawTouchWindowGuard.Window(1, 1, true, false, RawTouchWindowGuard.Bounds(0, 0, 101, 101))
        val overlay = RawTouchWindowGuard.Window(2, 2, false, false, RawTouchWindowGuard.Bounds(80, 40, 100, 60))
        assertTrue(RawTouchWindowGuard.permits(listOf(target, overlay), gesture.points))
        assertFalse(RawTouchWindowGuard.permits(listOf(target, overlay), gesture.windowCheckPoints))

        p.accept(line(45000, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(46000, "ABS_MT_POSITION_X", hex(20)))
        p.accept(line(47000, "SYN_REPORT", "00000000", "EV_SYN"))
        p.accept(line(48000, "ABS_MT_TRACKING_ID", "ffffffff"))
        val next = p.accept(line(49000, "SYN_REPORT", "00000000", "EV_SYN"))!!
        assertTrue(RawTouchWindowGuard.permits(listOf(target, overlay), next.windowCheckPoints))
    }
}
