package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class LiveMultiFrameGuardTest {
    private val p0 = LiveMultiPointerTracker.Pointer(0, 0, 1, 10, 20)
    private val p1 = LiveMultiPointerTracker.Pointer(1, 1, 2, 30, 40)
    private fun event(action: LiveMultiPointerTracker.Action, index: Int, vararg pointers: LiveMultiPointerTracker.Pointer) =
        LiveMultiPointerTracker.Event(action, index, pointers.toList(), 100, 110)
    private val frame = LiveMultiTouchFrameParser.Frame(emptyList(), emptyList(), 110, 100)

    @Test fun checksBothOldAndNewPositionsAndActivityBeforeForward() {
        val checked = mutableListOf<List<RawTouchParser.Point>>(); val forwarded = mutableListOf<LiveMultiPointerTracker.Action>()
        var activities = 0
        val guard = LiveMultiFrameGuard({ checked += it; true }, { activities++; true }, { forwarded += it.action; true })
        assertTrue(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)), 1, 99) { true })
        assertTrue(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, p0, p1)), 1, 99) { true })
        val moved = p1.copy(x = 35)
        assertTrue(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0, p0, moved)), 1, 99) { true })
        assertTrue(checked.last().containsAll(listOf(RawTouchParser.Point(30, 40), RawTouchParser.Point(35, 40))))
        assertEquals(1, activities); assertEquals(3, forwarded.size)
    }

    @Test fun windowChangeBetweenContactAndFramePreventsInjection() {
        var sent = false
        val guard = LiveMultiFrameGuard({ true }, { true }, { sent = true; true })
        assertFalse(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)), 1, 100) { true })
        assertFalse(sent)
        assertFalse(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)), 1, 0) { true })
    }

    @Test fun changedEpochOrUnsafeSecondFingerStopsBeforeForward() {
        val sent = mutableListOf<LiveMultiPointerTracker.Action>()
        val guard = LiveMultiFrameGuard({ points -> points.none { it.x == 30 } }, { true }, { sent += it.action; true })
        assertTrue(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)), 1, 0) { true })
        assertFalse(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, p0, p1)), 1, 0) { true })
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN), sent)
        val other = LiveMultiFrameGuard({ true }, { true }, { true })
        assertTrue(other.accept(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)), 1, 0) { true })
        assertFalse(other.accept(frame, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0, p0)), 2, 0) { true })
    }

    @Test fun cancellationNeverForwardsUnsupportedWireAction() {
        val sent = mutableListOf<LiveMultiPointerTracker.Action>()
        val guard = LiveMultiFrameGuard({ true }, { true }, { sent += it.action; true })
        assertTrue(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)), 1, 0) { true })
        assertFalse(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.CANCEL, 0, p0)), 1, 0) { true })
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN), sent)
    }

    @Test fun activityFailureBlocksFirstDown() {
        var sent = false
        val guard = LiveMultiFrameGuard({ true }, { false }, { sent = true; true })
        assertFalse(guard.accept(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)), 1, 0) { true })
        assertFalse(sent)
    }
}
