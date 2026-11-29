package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTouchParserTest {
    private fun parser(rotation: Int = 0) = LiveTouchParser(
        RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, rotation
    )
    private fun line(ms: Int, code: String, value: String, type: String = "EV_ABS", device: Int = 3) =
        "[ 1.${(ms * 1000).toString().padStart(6, '0')}] /dev/input/event$device: $type $code $value"
    private fun sync(ms: Int) = line(ms, "SYN_REPORT", "00000000", "EV_SYN")
    private fun down(p: LiveTouchParser) {
        assertNull(p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001")))
        assertNull(p.accept(line(1, "ABS_MT_POSITION_X", "0000000a")))
        assertNull(p.accept(line(2, "ABS_MT_POSITION_Y", "00000014")))
    }

    @Test fun idleSlotCoordinatesCanSeedDownAndSameFramePreparation() {
        val p = parser()
        p.accept(line(0, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(1, "ABS_MT_POSITION_Y", "00000028"))
        p.accept(sync(2))
        p.accept(line(3, "ABS_MT_TRACKING_ID", "00000001"))
        assertEquals(LiveTouchParser.Event.Down(10, 20, 1003), p.accept(sync(4)))

        val prepared = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        prepared.accept(line(0, "ABS_MT_POSITION_X", "00000014"))
        prepared.accept(line(1, "ABS_MT_POSITION_Y", "00000028"))
        prepared.accept(line(2, "ABS_MT_TRACKING_ID", "00000001"))
        prepared.accept(sync(3))
        prepared.accept(line(4, "ABS_MT_POSITION_X", "0000001e"))
        prepared.accept(line(5, "ABS_MT_POSITION_Y", "00000032"))
        prepared.accept(sync(6))
        prepared.accept(line(7, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertEquals(LiveTouchParser.Event.Prepared, prepared.accept(sync(8)))
    }

    @Test fun staleIdleCoordinatesCannotTurnTapIntoPreparation() {
        val p = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        p.accept(line(0, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(1, "ABS_MT_POSITION_Y", "00000028"))
        p.accept(sync(2))
        p.accept(line(3, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(4, "ABS_MT_POSITION_X", "0000001e"))
        p.accept(line(5, "ABS_MT_POSITION_Y", "00000032"))
        p.accept(sync(6))
        p.accept(line(7, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(sync(8)))
    }

    @Test fun preparationUsesObservedSlotStateWhenInitialAxesAreUnchanged() {
        val p = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        p.accept(line(0, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(1, "ABS_MT_POSITION_Y", "00000028"))
        p.accept(sync(2))
        p.accept(line(3, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(sync(4)) // kernel omitted both unchanged coordinates
        p.accept(line(5, "ABS_MT_POSITION_X", "0000001e"))
        p.accept(line(6, "ABS_MT_POSITION_Y", "00000032"))
        p.accept(sync(7))
        p.accept(line(8, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertEquals(LiveTouchParser.Event.Prepared, p.accept(sync(9)))

        val unknown = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        unknown.accept(line(0, "ABS_MT_TRACKING_ID", "00000001")); unknown.accept(sync(1))
        unknown.accept(line(2, "ABS_MT_POSITION_X", "0000001e")); unknown.accept(line(3, "ABS_MT_POSITION_Y", "00000032"))
        unknown.accept(sync(4)); unknown.accept(line(5, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(unknown.accept(sync(6)))
    }

    @Test fun preparationIgnoresMultipleUpdatesWithinOneFrame() {
        val p = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        p.accept(line(0, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(1, "ABS_MT_POSITION_Y", "00000028"))
        p.accept(line(2, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(3, "ABS_MT_POSITION_X", "0000001e"))
        p.accept(line(4, "ABS_MT_POSITION_Y", "00000032"))
        p.accept(sync(5))
        p.accept(line(6, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(sync(7)))

        p.accept(line(8, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(9, "ABS_MT_POSITION_X", "0000001e"))
        p.accept(line(10, "ABS_MT_POSITION_Y", "00000032"))
        p.accept(sync(11))
        p.accept(line(12, "ABS_MT_POSITION_X", "00000028"))
        p.accept(line(13, "ABS_MT_POSITION_Y", "0000003c"))
        p.accept(sync(14))
        p.accept(line(15, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertEquals(LiveTouchParser.Event.Prepared, p.accept(sync(16)))
    }

    @Test fun preparationDoesNotAttributePostReleaseSlotUpdatesToContact() {
        val p = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        down(p); p.accept(sync(3))
        p.accept(line(4, "ABS_MT_TRACKING_ID", "ffffffff"))
        p.accept(line(5, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(6, "ABS_MT_POSITION_Y", "00000028"))
        assertNull(p.accept(sync(7)))
    }

    @Test fun upUsesReleasedCoordinatesEvenIfIdleSlotChangesBeforeSync() {
        val p = parser()
        down(p)
        assertEquals(LiveTouchParser.Event.Down(0, 0, 1000), p.accept(sync(3)))
        p.accept(line(4, "ABS_MT_TRACKING_ID", "ffffffff"))
        p.accept(line(5, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(6, "ABS_MT_POSITION_Y", "00000028"))
        assertEquals(LiveTouchParser.Event.Up(0, 0, 1007), p.accept(sync(7)))
    }

    @Test fun emitsMovementBeforeReleaseAndKeepsTheEndPoint() {
        val p = parser()
        down(p)
        assertEquals(LiveTouchParser.Event.Down(0, 0, 1000), p.accept(sync(3)))
        p.accept(line(4, "ABS_MT_POSITION_X", "0000003c"))
        assertEquals(LiveTouchParser.Event.Move(50, 0, 1005), p.accept(sync(5)))
        assertNull(p.accept(sync(6)))
        p.accept(line(7, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertEquals(LiveTouchParser.Event.Up(50, 0, 1008), p.accept(sync(8)))
    }

    @Test fun usesVerifiedViewportAndStopsWhenContactFallsOutsideIt() {
        val device = RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..1079, 0..1919)
        val mapper = RawTouchCoordinateMapper(device.xAxis, device.yAxis, 1920, 1080, 1, 30, 1080, 2340, 0, 210, 1080, 1920)
        val p = LiveTouchParser(device, 1080, 1920, 1, coordinateMapper = mapper)
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", "0000012c")) // 300
        p.accept(line(2, "ABS_MT_POSITION_Y", "00000578")) // 1400
        assertEquals(LiveTouchParser.Event.Down(1496, 780, 1000), p.accept(sync(3)))
        p.accept(line(4, "ABS_MT_POSITION_Y", "00000000"))
        assertEquals(LiveTouchParser.Event.Failure, p.accept(sync(5)))
        assertNull(p.accept(sync(6)))
    }

    @Test fun carriesSlotCoordinatesAcrossContactsAndMapsRotation() {
        val p = parser(rotation = 1)
        down(p)
        assertEquals(LiveTouchParser.Event.Down(0, 100, 1000), p.accept(sync(3)))
        p.accept(line(4, "ABS_MT_TRACKING_ID", "ffffffff")); p.accept(sync(5))
        p.accept(line(6, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(7, "ABS_MT_POSITION_Y", "00000078"))
        assertEquals(LiveTouchParser.Event.Down(100, 100, 1006), p.accept(sync(8)))
    }

    @Test fun failsOnSecondContactAndNeverEmitsFurtherEvents() {
        val p = parser()
        down(p); p.accept(sync(3))
        p.accept(line(4, "ABS_MT_SLOT", "00000001"))
        assertEquals(LiveTouchParser.Event.Failure, p.accept(line(5, "ABS_MT_TRACKING_ID", "00000002")))
        assertNull(p.accept(sync(6)))
    }

    @Test fun preparationSeedsObservedCoordinatesWithoutEmittingThePreparationGesture() {
        val p = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", "00000014"))
        assertNull(p.accept(sync(2))) // the initial Y was omitted by the driver
        p.accept(line(3, "ABS_MT_POSITION_X", "0000001e"))
        p.accept(line(4, "ABS_MT_POSITION_Y", "00000032"))
        assertNull(p.accept(sync(5)))
        p.accept(line(6, "ABS_MT_POSITION_Y", "0000003c"))
        assertNull(p.accept(sync(7)))
        p.accept(line(8, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertEquals(LiveTouchParser.Event.Prepared, p.accept(sync(9)))
        p.accept(line(10, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(11, "ABS_MT_POSITION_Y", "00000046"))
        assertEquals(LiveTouchParser.Event.Down(20, 50, 1010), p.accept(sync(12)))
    }

    @Test fun preparationWaitsForMovementOnBothAxesAndRejectsOtherContacts() {
        val p = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 10..110, 20..220), 101, 201, 0, true)
        down(p); assertNull(p.accept(sync(3)))
        p.accept(line(4, "ABS_MT_POSITION_X", "00000014"))
        p.accept(line(5, "ABS_MT_TRACKING_ID", "ffffffff"))
        assertNull(p.accept(sync(6))) // Y did not change within this contact
        p.accept(line(7, "ABS_MT_TRACKING_ID", "00000002"))
        p.accept(line(8, "ABS_MT_SLOT", "00000001"))
        assertEquals(LiveTouchParser.Event.Failure, p.accept(line(9, "ABS_MT_TRACKING_ID", "00000003")))
    }

    @Test fun failsClosedForMissingCoordinatesDroppedFramesAndReversedTime() {
        val incomplete = parser()
        incomplete.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        incomplete.accept(line(1, "ABS_MT_POSITION_X", "0000000a"))
        assertEquals(LiveTouchParser.Event.Failure, incomplete.accept(sync(2)))
        val dropped = parser()
        down(dropped); dropped.accept(sync(3))
        assertEquals(LiveTouchParser.Event.Failure, dropped.accept(line(4, "SYN_DROPPED", "00000000", "EV_SYN")))
        val reversed = parser()
        down(reversed); reversed.accept(sync(3))
        assertEquals(LiveTouchParser.Event.Failure, reversed.accept(sync(2)))
    }

    @Test fun ignoresOtherDevicesAndHandlesSignedCoordinates() {
        val p = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", -100..100, -200..200), 101, 201, 0)
        assertNull(p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001", device = 4)))
        p.accept(line(0, "ABS_MT_TRACKING_ID", "00000001"))
        p.accept(line(1, "ABS_MT_POSITION_X", "ffffff9c"))
        p.accept(line(2, "ABS_MT_POSITION_Y", "ffffff38"))
        assertEquals(LiveTouchParser.Event.Down(0, 0, 1000), p.accept(sync(3)))
    }

    @Test fun windowChangeBetweenContactStartAndSyncIsNotHidden() {
        val p = parser()
        down(p)
        val event = p.accept(sync(3)) as LiveTouchParser.Event.Down
        val windowChangedAt = 1001L
        assertTrue("The contact began before the window change", event.timeMs <= windowChangedAt)
        assertTrue("The synchronization frame arrived after the window change", 1003L > windowChangedAt)
    }
}
