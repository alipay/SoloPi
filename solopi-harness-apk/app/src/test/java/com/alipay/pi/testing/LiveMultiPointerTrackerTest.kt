package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMultiPointerTrackerTest {
    private fun point(slot: Int, tracking: Long, x: Int, y: Int) = LiveMultiPointerTracker.Contact(slot, tracking, x, y)

    @Test fun twoContactsUseStableIdsAndCorrectPointerIndices() {
        val tracker = LiveMultiPointerTracker(100, 200)
        val first = point(8, 20, 10, 20)
        val second = point(3, 21, 60, 80)
        val down = tracker.accept(listOf(first), 1)!!.single()
        assertEquals(LiveMultiPointerTracker.Action.DOWN, down.action)
        assertEquals(0, down.pointers.single().id)
        val secondDown = tracker.accept(listOf(second, first), 2)!!.single()
        assertEquals(LiveMultiPointerTracker.Action.POINTER_DOWN, secondDown.action)
        assertEquals(1, secondDown.actionIndex)
        assertEquals(listOf(0, 1), secondDown.pointers.map { it.id })
        val move = tracker.accept(listOf(first.copy(x = 15), second.copy(y = 90)), 3)!!.single()
        assertEquals(LiveMultiPointerTracker.Action.MOVE, move.action)
        assertEquals(listOf(15, 60), move.pointers.map { it.x })
        val up = tracker.accept(listOf(second.copy(y = 90)), 4)!!.single()
        assertEquals(LiveMultiPointerTracker.Action.POINTER_UP, up.action)
        assertEquals(0, up.actionIndex)
        val lastUp = tracker.accept(emptyList(), 5)!!.single()
        assertEquals(LiveMultiPointerTracker.Action.UP, lastUp.action)
        assertEquals(1, lastUp.pointers.single().id)
        assertTrue(listOf(down, secondDown, move, up, lastUp).all { it.downTimeMs == 1L })
    }

    @Test fun finalCoordinatesAreDeliveredBeforePointerUp() {
        val tracker = LiveMultiPointerTracker(100, 200)
        val a = point(1, 10, 10, 20)
        val b = point(2, 11, 40, 50)
        tracker.accept(listOf(a, b), 100)
        val events = tracker.accept(listOf(b.copy(x = 45)), 110, listOf(a.copy(x = 15)))!!
        assertEquals(listOf(LiveMultiPointerTracker.Action.MOVE, LiveMultiPointerTracker.Action.POINTER_UP), events.map { it.action })
        assertEquals(listOf(15, 45), events[0].pointers.map { it.x })
        assertEquals(listOf(15, 45), events[1].pointers.map { it.x })
        assertTrue(events.all { it.downTimeMs == 100L })
        assertNull(tracker.accept(listOf(b), 120, listOf(a)))
        assertEquals(LiveMultiPointerTracker.Action.CANCEL, tracker.cancel(90)!!.action)
    }

    @Test fun malformedFrameStopsAndPreservesPointersForCancellation() {
        val tracker = LiveMultiPointerTracker(100, 200)
        tracker.accept(listOf(point(0, 1, 10, 10), point(1, 2, 20, 20)), 10)
        assertNull(tracker.accept(listOf(point(0, 1, 10, 10), point(1, 1, 20, 20)), 11))
        assertNull(tracker.accept(emptyList(), 12))
        val cancel = tracker.cancel(12)!!
        assertEquals(LiveMultiPointerTracker.Action.CANCEL, cancel.action)
        assertEquals(2, cancel.pointers.size)
        assertEquals(10L, cancel.downTimeMs)
        assertNull(tracker.cancel(13))
    }

    @Test fun slotReuseIsAReleaseThenNewDownAndTimesCannotGoBackwards() {
        val tracker = LiveMultiPointerTracker(100, 200)
        tracker.accept(listOf(point(4, 1, 10, 10)), 10)
        val replacement = tracker.accept(listOf(point(4, 2, 30, 30)), 11)!!
        assertEquals(listOf(LiveMultiPointerTracker.Action.UP, LiveMultiPointerTracker.Action.DOWN), replacement.map { it.action })
        assertTrue(replacement.all { it.pointers.single().id == 0 })
        assertNull(tracker.accept(emptyList(), 9))
    }
}
