package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawTouchTypeAAdapterTest {
    private val device = RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..1079, 0..1919, RawTouchDeviceDiscovery.Protocol.TYPE_A)
    private fun line(ms: Int, type: String, code: String, value: String = "00000000") =
        "[ 1.${(ms * 1000).toString().padStart(6, '0')}] $type $code $value"
    private fun frame(ms: Int, x: String, y: String, id: String = "00000001") = listOf(
        line(ms, "EV_ABS", "ABS_MT_TRACKING_ID", id), line(ms, "EV_ABS", "ABS_MT_POSITION_X", x),
        line(ms, "EV_ABS", "ABS_MT_POSITION_Y", y), line(ms, "EV_SYN", "SYN_MT_REPORT"), line(ms, "EV_SYN", "SYN_REPORT")
    )

    @Test fun completeFramesDriveRecordingAndLiveParsers() {
        val adapter = RawTouchTypeAAdapter(device)
        val recorded = RawTouchParser(device.path, device.xAxis, device.yAxis, 1080, 1920, 0)
        val live = LiveTouchParser(device, 1080, 1920, 0)
        val events = mutableListOf<LiveTouchParser.Event>()
        val gestures = mutableListOf<RawTouchParser.Gesture>()
        val input = listOf(line(0, "EV_KEY", "BTN_TOUCH", "DOWN")) +
            frame(10, "0000012c", "00000578") + frame(110, "00000258", "000004b0") +
            listOf(line(200, "EV_KEY", "BTN_TOUCH", "UP"), line(200, "EV_SYN", "SYN_MT_REPORT"), line(200, "EV_SYN", "SYN_REPORT"))
        input.flatMap(adapter::accept).forEach { event -> recorded.accept(event)?.let(gestures::add); live.accept(event)?.let(events::add) }
        assertEquals(listOf(RawTouchParser.Point(300, 1400), RawTouchParser.Point(600, 1200)), gestures.single().points)
        assertEquals(1000L, gestures.single().startedAtUptimeMs)
        assertEquals(200L, gestures.single().durationMs)
        assertEquals(listOf(LiveTouchParser.Event.Down(300, 1400, 1000), LiveTouchParser.Event.Move(600, 1200, 1110),
            LiveTouchParser.Event.Up(600, 1200, 1200)), events)
    }

    @Test fun existingContactIsIgnoredUntilReleaseAndNewDown() {
        val adapter = RawTouchTypeAAdapter(device)
        val partial = listOf(line(10, "EV_ABS", "ABS_MT_POSITION_X", "0000012c"),
            line(10, "EV_SYN", "SYN_MT_REPORT"), line(10, "EV_SYN", "SYN_REPORT"))
        assertTrue(partial.flatMap(adapter::accept).isEmpty())
        assertTrue(listOf(line(20, "EV_KEY", "BTN_TOUCH", "UP"), line(20, "EV_SYN", "SYN_REPORT")).flatMap(adapter::accept).isEmpty())
        val events = (listOf(line(30, "EV_KEY", "BTN_TOUCH", "DOWN")) + frame(40, "0000012c", "00000578")).flatMap(adapter::accept)
        assertEquals(4, events.size)
    }

    @Test fun preparationRequiresBothAxesToMoveBeforeLiveInput() {
        val adapter = RawTouchTypeAAdapter(device)
        val parser = LiveTouchParser(device, 1080, 1920, 0, requirePreparation = true)
        val input = listOf(line(0, "EV_KEY", "BTN_TOUCH", "DOWN")) +
            frame(10, "0000012c", "00000578") + frame(110, "00000258", "000004b0") +
            listOf(line(200, "EV_KEY", "BTN_TOUCH", "UP"), line(200, "EV_SYN", "SYN_MT_REPORT"), line(200, "EV_SYN", "SYN_REPORT"))
        assertEquals(listOf(LiveTouchParser.Event.Prepared), input.flatMap(adapter::accept).mapNotNull(parser::accept))
    }

    @Test fun rejectsIncompleteMultipleChangedAndDroppedFrames() {
        fun active(): RawTouchTypeAAdapter = RawTouchTypeAAdapter(device).also { adapter ->
            (listOf(line(0, "EV_KEY", "BTN_TOUCH", "DOWN")) + frame(10, "0000012c", "00000578")).forEach(adapter::accept)
        }
        assertTrue(runCatching { active().accept(line(20, "EV_SYN", "SYN_DROPPED")) }.isFailure)
        assertTrue(runCatching { active().accept(line(20, "EV_KEY", "BTN_TOOL_DOUBLETAP", "DOWN")) }.isFailure)
        assertTrue(runCatching { RawTouchTypeAAdapter(device).accept(line(0, "EV_ABS", "ABS_MT_SLOT")) }.isFailure)
        assertTrue(runCatching { RawTouchTypeAAdapter(device).let { it.accept(line(0, "EV_KEY", "BTN_TOUCH", "DOWN")); it.accept(line(1, "EV_KEY", "BTN_TOUCH", "UP")) } }.isFailure)
        assertTrue(runCatching { frame(20, "0000012c", "00000578", "00000002").forEach(active()::accept) }.isFailure)
        val incomplete = active()
        assertTrue(runCatching {
            listOf(line(20, "EV_ABS", "ABS_MT_TRACKING_ID", "00000001"), line(20, "EV_ABS", "ABS_MT_POSITION_X", "0000012c"),
                line(20, "EV_SYN", "SYN_MT_REPORT")).forEach(incomplete::accept)
        }.isFailure)
        val multiple = active()
        assertTrue(runCatching {
            val first = frame(20, "0000012c", "00000578").dropLast(1)
            val second = frame(20, "00000258", "000004b0", "00000002").dropLast(1)
            (first + second).forEach(multiple::accept)
        }.isFailure)
    }
}
