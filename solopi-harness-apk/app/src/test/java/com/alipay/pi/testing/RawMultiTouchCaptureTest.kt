package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawMultiTouchCaptureTest {
    private fun event(ms: Int, code: String, value: String, type: String = "EV_ABS") =
        "[ 1.${(ms * 1000).toString().padStart(6, '0')}] /dev/input/event3: $type $code $value"
    private fun sync(ms: Int) = event(ms, "SYN_REPORT", "00000000", "EV_SYN")
    private fun capture() = RawMultiTouchCapture(
        RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..100, 0..100), 101, 101, 0, 101, 101)

    @Test fun capturesTwoFingersFromCompleteFrames() {
        val capture = capture()
        val results = mutableListOf<RawMultiTouchCapture.Result>()
        listOf(event(0, "ABS_MT_TRACKING_ID", "00000001"), event(1, "ABS_MT_POSITION_X", "0000000a"),
            event(2, "ABS_MT_POSITION_Y", "00000014"), sync(3),
            event(4, "ABS_MT_SLOT", "00000001"), event(5, "ABS_MT_TRACKING_ID", "00000002"),
            event(6, "ABS_MT_POSITION_X", "00000050"), event(7, "ABS_MT_POSITION_Y", "0000005a"), sync(8),
            event(9, "ABS_MT_SLOT", "00000000"), event(10, "ABS_MT_POSITION_X", "0000000f"), sync(11),
            event(12, "ABS_MT_TRACKING_ID", "ffffffff"), sync(13),
            event(14, "ABS_MT_SLOT", "00000001"), event(15, "ABS_MT_TRACKING_ID", "ffffffff"), sync(16))
            .forEach { results += capture.accept(it) }
        val complete = results.single() as RawMultiTouchCapture.Result.Complete
        assertEquals(1000L, complete.startedAtUptimeMs)
        assertEquals(listOf("DOWN", "POINTER_DOWN", "MOVE", "POINTER_UP", "UP"), complete.samples.map { it.action.name })
        assertEquals(listOf(RawTouchParser.Point(10, 20), RawTouchParser.Point(80, 90)), complete.windowCheckPoints)
        assertTrue(RecordedMultiTouchSchedule.valid(complete.samples, 101, 101))
    }

    @Test fun rejectsLostSynchronizationAndDoesNotResume() {
        val capture = capture()
        assertEquals(listOf(RawMultiTouchCapture.Result.Failure), capture.accept(event(1, "SYN_DROPPED", "00000000", "EV_SYN")))
        assertTrue(capture.accept(sync(2)).isEmpty())
    }

    @Test fun rejectsThirdContactWithoutEmittingPartialGesture() {
        val capture = capture()
        val results = mutableListOf<RawMultiTouchCapture.Result>()
        listOf(event(0, "ABS_MT_TRACKING_ID", "00000001"), event(1, "ABS_MT_POSITION_X", "0000000a"),
            event(2, "ABS_MT_POSITION_Y", "00000014"), sync(3),
            event(4, "ABS_MT_SLOT", "00000001"), event(5, "ABS_MT_TRACKING_ID", "00000002"),
            event(6, "ABS_MT_POSITION_X", "00000050"), event(7, "ABS_MT_POSITION_Y", "0000005a"), sync(8),
            event(9, "ABS_MT_SLOT", "00000002"), event(10, "ABS_MT_TRACKING_ID", "00000003"))
            .forEach { results += capture.accept(it) }
        assertEquals(listOf(RawMultiTouchCapture.Result.Failure), results)
    }
}
