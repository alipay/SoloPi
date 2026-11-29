package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordedMultiTouchCollectorTest {
    private val first = LiveMultiPointerTracker.Contact(0, 10, 10, 20)
    private val second = LiveMultiPointerTracker.Contact(1, 11, 80, 90)

    @Test fun keepsPointerTransitionsAndRelativeTiming() {
        val tracker = LiveMultiPointerTracker(100, 100)
        val collector = RecordedMultiTouchCollector()
        fun feed(contacts: List<LiveMultiPointerTracker.Contact>, time: Long) =
            tracker.accept(contacts, time)!!.mapNotNull(collector::accept)
        assertTrue(feed(listOf(first), 1000).isEmpty())
        assertTrue(feed(listOf(first, second), 1010).isEmpty())
        assertTrue(feed(listOf(first.copy(x = 20), second.copy(x = 70)), 1040).isEmpty())
        assertTrue(feed(listOf(first.copy(x = 20)), 1060).isEmpty())
        val result = feed(emptyList(), 1080).single() as RecordedMultiTouchCollector.Result.Complete
        assertEquals(listOf("DOWN", "POINTER_DOWN", "MOVE", "POINTER_UP", "UP"), result.samples.map { it.action.name })
        assertEquals(listOf(0L, 10L, 40L, 60L, 80L), result.samples.map { it.offsetMs })
        assertEquals(listOf(0, 1), result.samples[1].pointers.map { it.id })
    }

    @Test fun rejectsOverlongGestureAndRecoversForNextGesture() {
        val tracker = LiveMultiPointerTracker(100, 100)
        val collector = RecordedMultiTouchCollector()
        fun feed(contacts: List<LiveMultiPointerTracker.Contact>, time: Long) =
            tracker.accept(contacts, time)!!.mapNotNull(collector::accept)
        feed(listOf(first), 1)
        feed(listOf(first, second), 2)
        assertEquals(RecordedMultiTouchCollector.Result.Rejected, feed(emptyList(), 30_002).single())
        feed(listOf(first), 30_003)
        assertEquals(RecordedMultiTouchCollector.Result.SingleTouch, feed(emptyList(), 30_004).single())
    }

    @Test fun cancellationDiscardsPartialGesture() {
        val tracker = LiveMultiPointerTracker(100, 100)
        val collector = RecordedMultiTouchCollector()
        assertNull(collector.accept(tracker.accept(listOf(first), 10)!!.single()))
        assertEquals(RecordedMultiTouchCollector.Result.Rejected, collector.accept(tracker.cancel(11)!!))
    }

    @Test fun sampleLimitRejectsWholeGesture() {
        val collector = RecordedMultiTouchCollector()
        val pointer = LiveMultiPointerTracker.Pointer(0, 0, 10, 10, 20)
        fun event(action: LiveMultiPointerTracker.Action, time: Long) =
            LiveMultiPointerTracker.Event(action, 0, listOf(pointer), 0, time)
        assertNull(collector.accept(event(LiveMultiPointerTracker.Action.DOWN, 0)))
        repeat(4095) { assertNull(collector.accept(event(LiveMultiPointerTracker.Action.MOVE, (it + 1).toLong()))) }
        assertEquals(RecordedMultiTouchCollector.Result.Rejected, collector.accept(event(LiveMultiPointerTracker.Action.UP, 4096)))
    }
}
