package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMultiInputSessionTest {
    private val display = LiveInputSession.Display(100, 200, 0)
    private val digest = "a".repeat(64)
    private fun p(id: Int, x: Int, y: Int) = LiveMultiPointerTracker.Pointer(id, id, id.toLong() + 10, x, y)

    @Test fun twoFingerLifecycleKeepsDownTimeAndRequiresNewActivityCheck() {
        val calls = mutableListOf<Pair<LiveMultiPointerTracker.Action, Long>>()
        val session = LiveMultiInputSession(display, 100, { true }) { action, _, _, down, _ -> calls += action to down; true }
        assertTrue(session.checkActivity(digest, digest))
        assertTrue(session.handle(1, LiveMultiPointerTracker.Action.DOWN, 0, listOf(p(0, 10, 20)), 101, display, digest))
        assertTrue(session.handle(2, LiveMultiPointerTracker.Action.POINTER_DOWN, 1, listOf(p(0, 10, 20), p(1, 30, 40)), 102, display, digest))
        assertTrue(session.handle(3, LiveMultiPointerTracker.Action.MOVE, 0, listOf(p(0, 15, 20), p(1, 35, 40)), 103, display, digest))
        assertTrue(session.handle(4, LiveMultiPointerTracker.Action.POINTER_UP, 0, listOf(p(0, 15, 20), p(1, 35, 40)), 104, display, digest))
        assertTrue(session.handle(5, LiveMultiPointerTracker.Action.UP, 0, listOf(p(1, 35, 40)), 105, display, digest))
        assertTrue(calls.all { it.second == 101L })
        assertFalse(session.handle(6, LiveMultiPointerTracker.Action.DOWN, 0, listOf(p(0, 1, 1)), 106, display, digest))
    }

    @Test fun changedIdentityAndUncoveredWindowCancelAllPointers() {
        val calls = mutableListOf<Pair<LiveMultiPointerTracker.Action, Int>>()
        val session = LiveMultiInputSession(display, 100, { true }) { action, _, pointers, _, _ -> calls += action to pointers.size; true }
        assertTrue(session.checkActivity(digest, digest))
        assertTrue(session.handle(1, LiveMultiPointerTracker.Action.DOWN, 0, listOf(p(0, 10, 20)), 101, display, digest))
        assertTrue(session.handle(2, LiveMultiPointerTracker.Action.POINTER_DOWN, 1, listOf(p(0, 10, 20), p(1, 30, 40)), 102, display, digest))
        assertFalse(session.handle(3, LiveMultiPointerTracker.Action.MOVE, 0,
            listOf(p(0, 10, 20), p(1, 30, 40).copy(trackingId = 99)), 103, display, digest))
        assertEquals(LiveMultiPointerTracker.Action.CANCEL to 2, calls.last())
        assertFalse(session.handle(4, LiveMultiPointerTracker.Action.UP, 0, listOf(p(0, 10, 20)), 104, display, digest))
    }

    @Test fun watchdogCancelsWhenWindowBecomesUnsafe() {
        var safe = true
        val calls = mutableListOf<LiveMultiPointerTracker.Action>()
        val session = LiveMultiInputSession(display, 100, { safe }) { action, _, _, _, _ -> calls += action; true }
        assertTrue(session.checkActivity(digest, digest))
        assertTrue(session.handle(1, LiveMultiPointerTracker.Action.DOWN, 0, listOf(p(0, 10, 20)), 101, display, digest))
        safe = false
        assertTrue(session.expire(102, display, digest))
        assertEquals(LiveMultiPointerTracker.Action.CANCEL, calls.last())
    }
}
