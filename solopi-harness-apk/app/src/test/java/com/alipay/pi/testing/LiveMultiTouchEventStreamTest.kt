package com.alipay.pi.testing

import java.io.EOFException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LiveMultiTouchEventStreamTest {
    private class Input : LiveMultiTouchEventStream.Input {
        val lines = LinkedBlockingQueue<String>()
        override fun readLine(): String = lines.take().let { if (it == "EOF") throw EOFException() else it }
        override fun close() { lines.offer("EOF") }
        fun send(code: String, value: String, type: String = "EV_ABS") { lines.put("[ 1.000000] $type $code $value") }
        fun sync() = send("SYN_REPORT", "00000000", "EV_SYN")
        fun slot(value: String) = send("ABS_MT_SLOT", value)
        fun down(id: String, x: String, y: String) {
            send("ABS_MT_TRACKING_ID", id); send("ABS_MT_POSITION_X", x); send("ABS_MT_POSITION_Y", y); sync()
        }
        fun prepare() {
            down("00000001", "00000010", "00000010")
            send("ABS_MT_POSITION_X", "00000020"); send("ABS_MT_POSITION_Y", "00000020"); sync()
            send("ABS_MT_TRACKING_ID", "ffffffff"); sync()
        }
    }
    private val device = RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..100, 0..200)

    @Test fun earlySlotCoordinatesSurvivePreparationAndTwoFingerLifecycle() {
        val input = Input(); val prepared = CountDownLatch(1); val delivered = CountDownLatch(4); val failed = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<LiveMultiPointerTracker.Event>())
        val stream = LiveMultiTouchEventStream.create(input, device, 101, 201, 0, null,
            { prepared.countDown(); true }, { _, frame -> events.addAll(frame); delivered.countDown(); true }, { failed.countDown() })
        input.send("ABS_MT_POSITION_X", "00000010"); input.send("ABS_MT_POSITION_Y", "00000010")
        input.send("ABS_MT_TRACKING_ID", "00000001"); input.sync()
        input.send("ABS_MT_POSITION_X", "00000020"); input.send("ABS_MT_POSITION_Y", "00000020"); input.sync()
        input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
        assertTrue(prepared.await(2, TimeUnit.SECONDS)); assertTrue(events.isEmpty())
        input.down("00000002", "00000032", "00000064")
        input.slot("00000001")
        input.send("ABS_MT_POSITION_X", "00000040"); input.send("ABS_MT_POSITION_Y", "00000080"); input.sync()
        input.send("ABS_MT_TRACKING_ID", "00000003"); input.sync()
        input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
        input.slot("00000000"); input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
        assertTrue(delivered.await(2, TimeUnit.SECONDS)); stream.close()
        assertFalse(failed.await(100, TimeUnit.MILLISECONDS))
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN, LiveMultiPointerTracker.Action.POINTER_DOWN,
            LiveMultiPointerTracker.Action.POINTER_UP, LiveMultiPointerTracker.Action.UP), events.map { it.action })
        assertEquals(64, events[1].pointers.last().x)
        assertEquals(128, events[1].pointers.last().y)
    }

    @Test fun earlyIncompleteSecondSlotStopsRatherThanReusingAnotherSlotsAxis() {
        val input = Input(); val prepared = CountDownLatch(1); val first = CountDownLatch(1); val failed = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<LiveMultiPointerTracker.Event>())
        val stream = LiveMultiTouchEventStream.create(input, device, 101, 201, 0, null,
            { prepared.countDown(); true }, { _, frame -> events.addAll(frame); first.countDown(); true }, { failed.countDown() })
        input.prepare(); assertTrue(prepared.await(2, TimeUnit.SECONDS))
        input.down("00000002", "00000032", "00000064")
        assertTrue(first.await(2, TimeUnit.SECONDS))
        input.slot("00000001"); input.send("ABS_MT_POSITION_X", "00000040"); input.sync()
        input.send("ABS_MT_TRACKING_ID", "00000003"); input.sync()
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals("frame_parser", stream.failureKind)
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN), events.map { it.action })
        stream.close()
    }

    @Test fun preparationIsLocalAndTwoFingerFramesAreDeliveredInOrder() {
        val input = Input(); val prepared = CountDownLatch(1); val delivered = CountDownLatch(4); val failed = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<LiveMultiPointerTracker.Event>())
        val stream = LiveMultiTouchEventStream.create(input, device, 101, 201, 0, null,
            { prepared.countDown(); true }, { _, frame -> events.addAll(frame); delivered.countDown(); true }, { failed.countDown() })
        input.prepare(); assertTrue(prepared.await(2, TimeUnit.SECONDS)); assertTrue(events.isEmpty())
        input.down("00000002", "00000032", "00000064")
        input.slot("00000001"); input.down("00000003", "00000040", "00000080")
        input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
        input.slot("00000000"); input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
        assertTrue(delivered.await(2, TimeUnit.SECONDS)); stream.close()
        assertFalse(failed.await(100, TimeUnit.MILLISECONDS))
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN, LiveMultiPointerTracker.Action.POINTER_DOWN,
            LiveMultiPointerTracker.Action.POINTER_UP, LiveMultiPointerTracker.Action.UP), events.map { it.action })
    }

    @Test fun preparationAllowsInitiallyOmittedAxisButRequiresCompleteGesture() {
        val input = Input(); val prepared = CountDownLatch(1); val delivered = CountDownLatch(1); val failed = CountDownLatch(1)
        val stream = LiveMultiTouchEventStream.create(input, device, 101, 201, 0, null,
            { prepared.countDown(); true }, { _, _ -> delivered.countDown(); true }, { failed.countDown() })
        input.send("ABS_MT_TRACKING_ID", "00000001")
        input.send("ABS_MT_POSITION_Y", "00000010"); input.sync()
        input.send("ABS_MT_POSITION_X", "00000010"); input.send("ABS_MT_POSITION_Y", "00000020"); input.sync()
        input.send("ABS_MT_POSITION_X", "00000020"); input.sync()
        input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
        assertTrue(prepared.await(2, TimeUnit.SECONDS))
        input.down("00000002", "00000032", "00000064")
        assertTrue(delivered.await(2, TimeUnit.SECONDS)); stream.close()
        assertFalse(failed.await(100, TimeUnit.MILLISECONDS))
    }

    @Test fun rejectedFrameStopsStream() {
        val input = Input(); val prepared = CountDownLatch(1); val failed = CountDownLatch(1)
        val stream = LiveMultiTouchEventStream.create(input, device, 101, 201, 0, null,
            { prepared.countDown(); true }, { _, _ -> false }, { failed.countDown() })
        input.prepare(); assertTrue(prepared.await(2, TimeUnit.SECONDS))
        input.down("00000002", "00000032", "00000064")
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals("downstream_rejected", stream.failureKind)
        stream.close()
    }
}
