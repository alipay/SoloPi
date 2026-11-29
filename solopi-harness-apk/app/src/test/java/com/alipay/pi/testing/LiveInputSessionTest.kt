package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveInputSessionTest {
    private val display = LiveInputSession.Display(100, 200, 0)
    private val calls = mutableListOf<LiveInputSession.Action>()
    private val activityA = "a".repeat(64)
    private val activityB = "b".repeat(64)
    private fun session(inject: (LiveInputSession.Action) -> Boolean = { true }) = LiveInputSession(display, 1000) { action, _, _, _, _ ->
        calls += action
        inject(action)
    }

    @Test fun failedCancelRemainsUnconfirmedAndCannotResume() {
        val s = session { it != LiveInputSession.Action.CANCEL }
        assertEquals(LiveInputSession.Result.OK, s.handle("DOWN 1 10 20", display, 1001))
        assertFalse(s.close(1002))
        assertFalse(s.close(1003))
        assertEquals(LiveInputSession.Result.FAILED, s.handle("MOVE 2 20 30", display, 1004))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
    }

    @Test fun guardedInputRequiresSameActivityAndCancelsOnChange() {
        val guarded = LiveInputSession(display, 1000, requireActivityGuard = true) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.OK, guarded.handle("CHECK 1 $activityA", display, 1001, activityA))
        assertEquals(LiveInputSession.Result.OK, guarded.handle("DOWN 2 10 20", display, 1002, activityA))
        assertEquals(LiveInputSession.Result.FAILED, guarded.handle("MOVE 3 20 30", display, 1003, activityB))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
    }

    @Test fun guardedInputRejectsMismatchBeforeDownAndRequiresNewCheckAfterUp() {
        val mismatch = LiveInputSession(display, 1000, requireActivityGuard = true) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.FAILED, mismatch.handle("CHECK 1 $activityA", display, 1001, activityB))
        assertTrue(calls.isEmpty())
        val guarded = LiveInputSession(display, 1000, requireActivityGuard = true) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.OK, guarded.handle("CHECK 1 $activityA", display, 1001, activityA))
        assertEquals(LiveInputSession.Result.OK, guarded.handle("DOWN 2 10 20", display, 1002, activityA))
        assertEquals(LiveInputSession.Result.OK, guarded.handle("UP 3 10 20", display, 1003, activityA))
        assertEquals(LiveInputSession.Result.FAILED, guarded.handle("DOWN 4 10 20", display, 1004, activityA))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.UP), calls)
    }

    @Test fun blockedPeerWindowRejectsDownAndCancelsAnExistingTouch() {
        var allowed = false
        val blocked = LiveInputSession(display, 1000, windowPermits = { allowed }) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.FAILED, blocked.handle("DOWN 1 10 20", display, 1001))
        assertTrue(calls.isEmpty())
        allowed = true
        val held = LiveInputSession(display, 1000, windowPermits = { allowed }) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.OK, held.handle("DOWN 1 10 20", display, 1001))
        allowed = false
        assertEquals(LiveInputSession.Result.FAILED, held.handle("MOVE 2 15 25", display, 1002))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
    }

    @Test fun watchdogCancelsHeldTouchWhenPeerWindowBecomesUnsafe() {
        var allowed = true
        val held = LiveInputSession(display, 1000, windowPermits = { allowed }) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.OK, held.handle("DOWN 1 10 20", display, 1001))
        allowed = false
        assertTrue(held.expire(1100))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
    }

    @Test fun acceptsOrderedDownMoveUpAndStop() {
        val s = session()
        assertEquals(LiveInputSession.Result.OK, s.handle("DOWN 1 10 20", display, 1001))
        assertEquals(LiveInputSession.Result.OK, s.handle("MOVE 2 15 25", display, 1002))
        assertEquals(LiveInputSession.Result.OK, s.handle("UP 3 15 25", display, 1003))
        assertEquals(LiveInputSession.Result.STOPPED, s.handle("STOP 4", display, 1004))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.MOVE, LiveInputSession.Action.UP), calls)
    }

    @Test fun malformedOutOfOrderAndChangedDisplayCancelHeldTouch() {
        val inputs = listOf("MOVE 3 10 20", "MOVE 2 100 20", "MOVE 2 -1 20", "MOVE 2 10 20 extra")
        for (input in inputs) {
            calls.clear()
            val s = session()
            assertEquals(LiveInputSession.Result.OK, s.handle("DOWN 1 10 20", display, 1001))
            assertEquals(LiveInputSession.Result.FAILED, s.handle(input, display, 1002))
            assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
            assertEquals(LiveInputSession.Result.FAILED, s.handle("UP 2 10 20", display, 1003))
        }
        calls.clear()
        val s = session()
        s.handle("DOWN 1 10 20", display, 1001)
        assertEquals(LiveInputSession.Result.FAILED, s.handle("MOVE 2 10 20", display.copy(rotation = 1), 1002))
        assertEquals(LiveInputSession.Action.CANCEL, calls.last())
    }

    @Test fun streamCloseAndWatchdogCancelDown() {
        val s = session()
        s.handle("DOWN 1 10 20", display, 1001)
        assertFalse(s.expire(31_001))
        assertTrue(s.expire(31_002))
        assertEquals(LiveInputSession.Action.CANCEL, calls.last())
        assertTrue(s.close(31_003))
        calls.clear()
        val other = session()
        other.handle("DOWN 1 10 20", display, 1001)
        assertTrue(other.close(1002))
        assertEquals(LiveInputSession.Action.CANCEL, calls.last())
    }

    @Test fun replayReleaseAllowanceRemainsBounded() {
        val s = LiveInputSession(display, 1000, maxHoldMs = LiveInputSession.REPLAY_MAX_HOLD_MS) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.OK, s.handle("DOWN 1 10 20", display, 1001))
        assertFalse(s.expire(31_002))
        assertFalse(s.expire(33_001))
        assertTrue(s.expire(33_002))
        assertEquals(LiveInputSession.Action.CANCEL, calls.last())
    }

    @Test fun replayHeartbeatKeepsHeldPointerAliveAndSilenceCancelsIt() {
        val s = LiveInputSession(display, 1000, maxHoldMs = LiveInputSession.REPLAY_MAX_HOLD_MS, maxIdleMs = 4_000) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.OK, s.handle("DOWN 1 10 20", display, 1001))
        assertFalse(s.expire(5001))
        assertEquals(LiveInputSession.Result.OK, s.handle("PING 2", display, 5001))
        assertFalse(s.expire(9001))
        assertTrue(s.expire(9002))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
        calls.clear()
        val late = LiveInputSession(display, 1000, maxIdleMs = 4_000) { action, _, _, _, _ -> calls.add(action); true }
        assertEquals(LiveInputSession.Result.OK, late.handle("DOWN 1 10 20", display, 1001))
        assertEquals(LiveInputSession.Result.FAILED, late.handle("PING 2", display, 5002))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
    }

    @Test fun failedOrUnconfirmedInjectionRemainsFailed() {
        val s = session { false }
        assertEquals(LiveInputSession.Result.FAILED, s.handle("DOWN 1 10 20", display, 1001))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), calls)
        assertFalse(s.close(1002))
    }
}
