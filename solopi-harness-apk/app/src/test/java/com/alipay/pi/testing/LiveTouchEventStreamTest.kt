package com.alipay.pi.testing

import java.io.EOFException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTouchEventStreamTest {
    private class FakeInput : LiveTouchEventStream.Input {
        val lines = LinkedBlockingQueue<String>()
        override fun readLine(): String = lines.take().let { if (it == "EOF") throw EOFException() else it }
        override fun close() { lines.offer("EOF") }
        fun send(code: String, value: String, type: String = "EV_ABS") {
            lines.put("[ 1.000000] $type $code $value")
        }
    }

    private fun parser() = LiveTouchParser(RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..100, 0..200), 101, 201, 0)
    private fun down(input: FakeInput) {
        input.send("ABS_MT_TRACKING_ID", "00000001")
        input.send("ABS_MT_POSITION_X", "00000032")
        input.send("ABS_MT_POSITION_Y", "00000064")
        input.send("SYN_REPORT", "00000000", "EV_SYN")
    }

    @Test fun deliversLiveFramesAndExplicitCloseIsNotFailure() {
        val input = FakeInput()
        val received = mutableListOf<LiveTouchParser.Event>()
        val events = CountDownLatch(2)
        val failed = CountDownLatch(1)
        val stream = LiveTouchEventStream.startForTest(input, parser(), { synchronized(received) { received += it }; events.countDown(); true }, { failed.countDown() })
        down(input)
        input.send("ABS_MT_POSITION_Y", "00000078")
        input.send("SYN_REPORT", "00000000", "EV_SYN")
        assertTrue(events.await(2, TimeUnit.SECONDS))
        stream.close()
        assertFalse(failed.await(100, TimeUnit.MILLISECONDS))
        assertEquals(LiveTouchParser.Event.Down(50, 100, 1000), received[0])
        assertEquals(LiveTouchParser.Event.Move(50, 120, 1000), received[1])
    }

    @Test fun downstreamRejectionTerminatesStream() {
        val input = FakeInput()
        val failed = CountDownLatch(1)
        val stream = LiveTouchEventStream.startForTest(input, parser(), { false }, { failed.countDown() })
        down(input)
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        stream.close()
    }
}
