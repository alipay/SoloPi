package com.alipay.pi.testing

import java.io.EOFException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawTouchEventStreamTest {
    private fun parser() = RawTouchParser("/dev/input/event3", 0..100, 0..100, 101, 101, 0)

    @Test fun completeMultiTouchIsNotCountedAsSkippedAndCanBeSaved() {
        val raw = listOf(
            "EV_ABS ABS_MT_TRACKING_ID 00000001", "EV_ABS ABS_MT_POSITION_X 0000000a", "EV_ABS ABS_MT_POSITION_Y 00000014", "EV_SYN SYN_REPORT 00000000",
            "EV_ABS ABS_MT_SLOT 00000001", "EV_ABS ABS_MT_TRACKING_ID 00000002", "EV_ABS ABS_MT_POSITION_X 00000050", "EV_ABS ABS_MT_POSITION_Y 0000005a", "EV_SYN SYN_REPORT 00000000",
            "EV_ABS ABS_MT_SLOT 00000000", "EV_ABS ABS_MT_TRACKING_ID ffffffff", "EV_SYN SYN_REPORT 00000000",
            "EV_ABS ABS_MT_SLOT 00000001", "EV_ABS ABS_MT_TRACKING_ID ffffffff", "EV_SYN SYN_REPORT 00000000")
        val lines = raw.mapIndexed { i, value -> "[ 1.${(i * 1000).toString().padStart(6, '0')}] /dev/input/event3: $value" }.iterator()
        val closed = CountDownLatch(1)
        val input = object : RawTouchEventStream.Input {
            override fun readLine() = if (lines.hasNext()) lines.next() else throw EOFException()
            override fun close() { closed.countDown() }
        }
        var skipped = 0
        val captured = mutableListOf<RawMultiTouchCapture.Result.Complete>()
        val device = RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..100, 0..100)
        val session = RawTouchEventStream.startMultiForTest(input, parser(), RawMultiTouchCapture(device, 101, 101, 0, 101, 101),
            { skipped++ }, { captured += it })
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(RawTouchEventStream.State.ENDED, session.state)
        assertEquals(0, skipped)
        val step = RawMultiTouchStepFactory.create(captured.single(), 101, 101, 0)!!
        assertEquals("phone_recorded_multi_touch", step.toolName)
        assertTrue(RecordedDisplayMapper.map(step, step.recordedDisplay).isSuccess)
    }

    @Test fun stopClosesBlockedReaderWithoutDeliveringLateEvents() {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val input = object : RawTouchEventStream.Input {
            override fun readLine(): String {
                reading.countDown()
                closed.await(2, TimeUnit.SECONDS)
                throw EOFException()
            }
            override fun close() { closed.countDown() }
        }
        val session = RawTouchEventStream.startForTest(input, parser()) { error("unexpected gesture") }
        assertTrue(reading.await(2, TimeUnit.SECONDS))
        session.close()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(RawTouchEventStream.State.STOPPED, session.state)
    }

    @Test fun oversizedInputFailsAndClosesStream() {
        val closed = CountDownLatch(1)
        val input = object : RawTouchEventStream.Input {
            override fun readLine() = "x".repeat(513)
            override fun close() { closed.countDown() }
        }
        val session = RawTouchEventStream.startForTest(input, parser()) { error("unexpected gesture") }
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(RawTouchEventStream.State.FAILED, session.state)
    }

    @Test fun deliversCompletedGestureAndClosesAtEnd() {
        val lines = listOf(
            "[ 1.000000] /dev/input/event3: EV_ABS ABS_MT_TRACKING_ID 00000001",
            "[ 1.001000] /dev/input/event3: EV_ABS ABS_MT_POSITION_X 0000000a",
            "[ 1.002000] /dev/input/event3: EV_ABS ABS_MT_POSITION_Y 00000014",
            "[ 1.003000] /dev/input/event3: EV_SYN SYN_REPORT 00000000",
            "[ 1.004000] /dev/input/event3: EV_ABS ABS_MT_TRACKING_ID ffffffff",
            "[ 1.005000] /dev/input/event3: EV_SYN SYN_REPORT 00000000"
        ).iterator()
        val closed = CountDownLatch(1)
        val received = mutableListOf<RawTouchParser.Gesture>()
        val input = object : RawTouchEventStream.Input {
            override fun readLine(): String = if (lines.hasNext()) lines.next() else throw EOFException()
            override fun close() { closed.countDown() }
        }
        val session = RawTouchEventStream.startForTest(input, parser()) { received.add(it) }
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(RawTouchEventStream.State.ENDED, session.state)
        assertEquals(listOf(RawTouchParser.Point(10, 20)), received.single().points)
    }

    @Test fun lostKernelEventsStopStreamAndReportFailureWithoutDiscardingDeliveredGesture() {
        val lines = listOf(
            "[ 1.000000] EV_ABS ABS_MT_TRACKING_ID 00000001",
            "[ 1.001000] EV_ABS ABS_MT_POSITION_X 0000000a",
            "[ 1.002000] EV_ABS ABS_MT_POSITION_Y 00000014",
            "[ 1.003000] EV_SYN SYN_REPORT 00000000",
            "[ 1.004000] EV_ABS ABS_MT_TRACKING_ID ffffffff",
            "[ 1.005000] EV_SYN SYN_REPORT 00000000",
            "[ 1.006000] EV_SYN SYN_DROPPED 00000000"
        ).iterator()
        val failed = CountDownLatch(1)
        val received = mutableListOf<RawTouchParser.Gesture>()
        val input = object : RawTouchEventStream.Input {
            override fun readLine(): String = if (lines.hasNext()) lines.next() else throw EOFException()
            override fun close() = Unit
        }
        val session = RawTouchEventStream.startForTest(input, parser(), { failed.countDown() }) { received.add(it) }
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals(RawTouchEventStream.State.FAILED, session.state)
        assertEquals(listOf(RawTouchParser.Point(10, 20)), received.single().points)
    }
}
