package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class LiveMultiIngressTest {
    private fun p(id: Int, x: Int, y: Int) = LiveMultiPointerTracker.Pointer(id, id, 10L + id, x, y)
    private fun event(action: LiveMultiPointerTracker.Action, index: Int, vararg points: LiveMultiPointerTracker.Pointer) =
        LiveMultiPointerTracker.Event(action, index, points.toList(), 100, 110)
    private val frame = LiveMultiTouchFrameParser.Frame(emptyList(), emptyList(), 110, 100)

    @Test fun emittedMovesKeepTheirOwnFrameWhenLaterEventsFlushThem() {
        val emitted = mutableListOf<Pair<LiveMultiTouchFrameParser.Frame, LiveMultiPointerTracker.Event>>()
        val ingress = LiveMultiIngress { original, event -> emitted += original to event; true }
        val a = p(0, 10, 10)
        val down = event(LiveMultiPointerTracker.Action.DOWN, 0, a)
        val move = event(LiveMultiPointerTracker.Action.MOVE, 0, p(0, 50, 10))
        val reverse = event(LiveMultiPointerTracker.Action.MOVE, 0, p(0, 20, 10))
        val up = event(LiveMultiPointerTracker.Action.UP, 0, p(0, 20, 10))
        val firstFrame = frame.copy(timeMs = 111, earliestDownMs = 100)
        val nextFrame = frame.copy(timeMs = 112, earliestDownMs = 101)
        val upFrame = frame.copy(timeMs = 113, earliestDownMs = 102)
        assertTrue(ingress.offer(frame, listOf(down)))
        assertTrue(ingress.offer(firstFrame, listOf(move)))
        assertTrue(ingress.offer(nextFrame, listOf(reverse)))
        assertTrue(ingress.offer(upFrame, listOf(up)))
        assertEquals(listOf(frame, firstFrame, nextFrame, upFrame), emitted.map { it.first })
        assertEquals(listOf(down, move, reverse, up), emitted.map { it.second })
    }

    @Test fun laterFrameCannotHideWindowChangeFromPendingMove() {
        var windowChange = 0L
        val forwarded = mutableListOf<LiveMultiPointerTracker.Action>()
        val guard = LiveMultiFrameGuard({ true }, { true }, { forwarded += it.action; true })
        val ingress = LiveMultiIngress { original, event ->
            guard.accept(original, listOf(event), 1, windowChange) { true }
        }
        val point = p(0, 10, 10)
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, point))))
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0, p(0, 50, 10)))))
        windowChange = 100
        val later = frame.copy(timeMs = 120, earliestDownMs = 110)
        assertFalse(ingress.offer(later, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0, p(0, 20, 10)))))
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN), forwarded)
    }

    @Test fun reducesFramesBeforeQueueAndPreservesTransitions() {
        val queued = mutableListOf<LiveMultiPointerTracker.Event>()
        val ingress = LiveMultiIngress { _, event -> queued += event; true }
        val a = p(0, 10, 10); val b = p(1, 90, 90)
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, a))))
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, a, b))))
        repeat(400) { i ->
            assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0,
                p(0, 20 + i % 3, 20), p(1, 80 - i % 3, 80)))))
        }
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.POINTER_UP, 1, a, b))))
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.UP, 0, a))))
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN, LiveMultiPointerTracker.Action.POINTER_DOWN,
            LiveMultiPointerTracker.Action.MOVE, LiveMultiPointerTracker.Action.POINTER_UP, LiveMultiPointerTracker.Action.UP), queued.map { it.action })
        ingress.close(); assertFalse(ingress.flush())
    }

    @Test fun flushAndQueueFailureAreReported() {
        var attempts = 0
        val ingress = LiveMultiIngress { _, _ -> ++attempts < 2 }
        val a = p(0, 10, 10)
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, a))))
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0, p(0, 11, 11)))))
        assertFalse(ingress.flush())
        assertFalse(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.UP, 0, a))))
    }

    @Test fun skippedIntermediateTouchCannotBypassWindowObstruction() {
        val windows = listOf(
            RawTouchWindowGuard.Window(1, 0, true, false, RawTouchWindowGuard.Bounds(0, 0, 100, 100)),
            RawTouchWindowGuard.Window(2, 1, false, false, RawTouchWindowGuard.Bounds(45, 45, 55, 55))
        )
        val emitted = mutableListOf<LiveMultiPointerTracker.Action>()
        val guard = LiveMultiFrameGuard({ points -> RawTouchWindowGuard.permits(windows, points) }, { true },
            { emitted += it.action; true })
        val ingress = LiveMultiIngress { currentFrame, currentEvent ->
            guard.accept(currentFrame, listOf(currentEvent), 1, 0) { true }
        }
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p(0, 10, 50)))))
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0, p(0, 50, 50)))))
        assertTrue(ingress.offer(frame, listOf(event(LiveMultiPointerTracker.Action.MOVE, 0, p(0, 90, 50)))))
        assertFalse(ingress.flush())
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN), emitted)
    }

    @Test fun malformedFrameDoesNotEmit() {
        var calls = 0
        val ingress = LiveMultiIngress { _, _ -> calls++; true }
        assertFalse(ingress.offer(frame.copy(earliestDownMs = null), listOf(event(LiveMultiPointerTracker.Action.DOWN, 0, p(0, 1, 1)))))
        assertEquals(0, calls)
    }
}
