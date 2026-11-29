package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMultiTouchFrameParserTest {
    private fun line(ms: Int, code: String, value: String, type: String = "EV_ABS") =
        "[ 1.${(ms * 1000).toString().padStart(6, '0')}] /dev/input/event3: $type $code $value"
    private fun sync(ms: Int) = line(ms, "SYN_REPORT", "00000000", "EV_SYN")
    private fun parser() = LiveMultiTouchFrameParser(
        RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..100, 0..200), 101, 201, 0)

    @Test fun slotCoordinatesCanPrecedeTrackingIdWithoutGuessingMissingAxes() {
        val p = parser()
        p.accept(line(0, "ABS_MT_SLOT", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2, "ABS_MT_POSITION_Y", "00000014"))
        assertTrue((p.accept(sync(3)) as LiveMultiTouchFrameParser.Result.Complete).frame.contacts.isEmpty())
        p.accept(line(4, "ABS_MT_TRACKING_ID", "00000002"))
        val contact = (p.accept(sync(5)) as LiveMultiTouchFrameParser.Result.Complete).frame.contacts.single()
        assertEquals(10, contact.x)
        assertEquals(20, contact.y)

        val missing = parser()
        missing.accept(line(0, "ABS_MT_POSITION_X", "0000000a"))
        missing.accept(line(1, "ABS_MT_TRACKING_ID", "00000001"))
        assertEquals(LiveMultiTouchFrameParser.Result.Failure, missing.accept(sync(2)))
        val invalid = parser()
        assertEquals(LiveMultiTouchFrameParser.Result.Failure, invalid.accept(line(0, "ABS_MT_POSITION_X", "00000065")))
    }

    @Test fun completeFramesDriveTwoPointersAndPreserveLiftCoordinates() {
        val p = parser()
        val tracker = LiveMultiPointerTracker(101, 201)
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2, "ABS_MT_POSITION_Y", "00000014"))
        val first = (p.accept(sync(3)) as LiveMultiTouchFrameParser.Result.Complete).frame
        assertEquals(1000L, first.earliestDownMs)
        assertEquals(LiveMultiPointerTracker.Action.DOWN, tracker.accept(first.contacts, first.timeMs, first.released)!!.single().action)

        p.accept(line(4, "ABS_MT_SLOT", "00000001"))
        p.accept(line(5, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(6, "ABS_MT_POSITION_X", "00000032"))
        p.accept(line(7, "ABS_MT_POSITION_Y", "00000064"))
        val second = (p.accept(sync(8)) as LiveMultiTouchFrameParser.Result.Complete).frame
        assertEquals(LiveMultiPointerTracker.Action.POINTER_DOWN, tracker.accept(second.contacts, second.timeMs, second.released)!!.single().action)

        p.accept(line(9, "ABS_MT_SLOT", "00000000"))
        p.accept(line(10, "ABS_MT_POSITION_X", "0000000f"))
        p.accept(line(11, "ABS_MT_TRACKING_ID", "ffffffff"))
        val lifted = (p.accept(sync(12)) as LiveMultiTouchFrameParser.Result.Complete).frame
        val transitions = tracker.accept(lifted.contacts, lifted.timeMs, lifted.released)!!
        assertEquals(listOf(LiveMultiPointerTracker.Action.MOVE, LiveMultiPointerTracker.Action.POINTER_UP), transitions.map { it.action })
        assertEquals(15, transitions.last().pointers.first().x)
        assertTrue(transitions.all { it.downTimeMs == first.timeMs })
    }

    @Test fun invalidFramesFailClosed() {
        val missing = parser()
        missing.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        assertEquals(LiveMultiTouchFrameParser.Result.Failure, missing.accept(sync(1)))
        assertNull(missing.accept(sync(2)))
        val duplicate = parser()
        duplicate.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        duplicate.accept(line(1, "ABS_MT_SLOT", "00000001"))
        assertEquals(LiveMultiTouchFrameParser.Result.Failure, duplicate.accept(line(2, "ABS_MT_TRACKING_ID", "00000001")))
        val dropped = parser()
        assertEquals(LiveMultiTouchFrameParser.Result.Failure, dropped.accept(line(0, "SYN_DROPPED", "00000000", "EV_SYN")))
    }

    @Test fun slotReuseInSameFrameEmitsOldUpBeforeNewDown() {
        val p = parser()
        val tracker = LiveMultiPointerTracker(101, 201)
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2, "ABS_MT_POSITION_Y", "00000014"))
        val first = (p.accept(sync(3)) as LiveMultiTouchFrameParser.Result.Complete).frame
        tracker.accept(first.contacts, first.timeMs, first.released)
        p.accept(line(4, "ABS_MT_POSITION_X", "0000000f"))
        p.accept(line(5, "ABS_MT_TRACKING_ID", "ffffffff"))
        p.accept(line(6, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(7, "ABS_MT_POSITION_X", "00000028"))
        val next = (p.accept(sync(8)) as LiveMultiTouchFrameParser.Result.Complete).frame
        assertEquals(1000L, next.earliestDownMs)
        val events = tracker.accept(next.contacts, next.timeMs, next.released)!!
        assertEquals(listOf(LiveMultiPointerTracker.Action.MOVE, LiveMultiPointerTracker.Action.UP, LiveMultiPointerTracker.Action.DOWN), events.map { it.action })
        assertEquals(15, events[1].pointers.single().x)
        assertEquals(40, events[2].pointers.single().x)
        assertEquals(first.timeMs, events[1].downTimeMs)
        assertEquals(next.timeMs, events[2].downTimeMs)
        val following = (p.accept(sync(9)) as LiveMultiTouchFrameParser.Result.Complete).frame
        assertEquals(1006L, following.earliestDownMs)
    }

    @Test fun rejectsThirdContactAndMapsRotatedCoordinates() {
        val p = LiveMultiTouchFrameParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..100, 0..200), 101, 201, 1)
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", "0000000a"))
        p.accept(line(2, "ABS_MT_POSITION_Y", "00000014"))
        val first = (p.accept(sync(3)) as LiveMultiTouchFrameParser.Result.Complete).frame.contacts.single()
        assertEquals(20, first.x)
        assertEquals(90, first.y)
        p.accept(line(4, "ABS_MT_SLOT", "00000001"))
        p.accept(line(5, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(6, "ABS_MT_SLOT", "00000002"))
        assertEquals(LiveMultiTouchFrameParser.Result.Failure, p.accept(line(7, "ABS_MT_TRACKING_ID", "00000003")))
        assertNull(p.accept(sync(8)))
    }
}
