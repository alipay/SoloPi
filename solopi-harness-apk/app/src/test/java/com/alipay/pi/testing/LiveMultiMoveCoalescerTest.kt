package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class LiveMultiMoveCoalescerTest {
    private fun pointer(id: Int, x: Int, y: Int) = LiveMultiPointerTracker.Pointer(id, id, 100L + id, x, y)
    private fun event(action: LiveMultiPointerTracker.Action, vararg pointers: LiveMultiPointerTracker.Pointer, index: Int = 0) =
        LiveMultiPointerTracker.Event(action, index, pointers.toList(), 1, 2)

    @Test fun monotonicTwoFingerMovesCollapseWithoutChangingPointerTransitions() {
        val sent = mutableListOf<LiveMultiPointerTracker.Event>()
        val coalescer = LiveMultiMoveCoalescer { sent += it; true }
        val a = pointer(0, 10, 10); val b = pointer(1, 90, 90)
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.DOWN, a)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, a, b, index = 1)))
        repeat(50) { i -> assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 11 + i, 11 + i), pointer(1, 89 - i, 89 - i)))) }
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_UP, pointer(0, 60, 60), pointer(1, 40, 40), index = 1)))
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN, LiveMultiPointerTracker.Action.POINTER_DOWN,
            LiveMultiPointerTracker.Action.MOVE, LiveMultiPointerTracker.Action.POINTER_UP), sent.map { it.action })
        assertEquals(listOf(pointer(0, 60, 60), pointer(1, 40, 40)), sent[2].pointers)
    }

    @Test fun reversalFlushesBeforeAnIntermediatePointLeavesThePeerRectangle() {
        val sent = mutableListOf<LiveMultiPointerTracker.Event>()
        val coalescer = LiveMultiMoveCoalescer { sent += it; true }
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.DOWN, pointer(0, 0, 0))))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 10, 10))))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 5, 15))))
        assertEquals(pointer(0, 10, 10), sent.last().pointers.single())
        assertTrue(coalescer.flush())
        assertEquals(pointer(0, 5, 15), sent.last().pointers.single())
    }

    @Test fun pinchReversalPreservesEachFingersTurningPoint() {
        val sent = mutableListOf<LiveMultiPointerTracker.Event>()
        val coalescer = LiveMultiMoveCoalescer { sent += it; true }
        val left = pointer(0, 10, 10); val right = pointer(1, 90, 90)
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.DOWN, left)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, left, right, index = 1)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 30, 30), pointer(1, 70, 70))))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 20, 20), pointer(1, 80, 80))))
        assertEquals(3, sent.size)
        assertEquals(listOf(pointer(0, 30, 30), pointer(1, 70, 70)), sent.last().pointers)
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 5, 5), pointer(1, 95, 95))))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 20, 20), pointer(1, 80, 80))))
        assertEquals(4, sent.size)
        assertEquals(listOf(pointer(0, 5, 5), pointer(1, 95, 95)), sent.last().pointers)
    }

    @Test fun smallFingerJitterDoesNotFillTheQueue() {
        val sent = mutableListOf<LiveMultiPointerTracker.Event>()
        val coalescer = LiveMultiMoveCoalescer { sent += it; true }
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.DOWN, pointer(0, 10, 10))))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, pointer(0, 10, 10), pointer(1, 90, 90), index = 1)))
        repeat(400) { i ->
            val jitter = if (i % 2 == 0) 1 else -1
            assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 10 + jitter, 10), pointer(1, 90 - jitter, 90))))
        }
        assertTrue(coalescer.flush())
        assertTrue("small jitter should remain bounded", sent.size <= 4)
    }

    @Test fun everyDroppedFrameIsCoveredByPeerEndpointBounds() {
        val random = java.util.Random(711)
        val sent = mutableListOf<LiveMultiPointerTracker.Event>()
        val source = mutableListOf<LiveMultiPointerTracker.Event>()
        val coalescer = LiveMultiMoveCoalescer { sent += it; true }
        val down = event(LiveMultiPointerTracker.Action.DOWN, pointer(0, 20, 30))
        val joined = event(LiveMultiPointerTracker.Action.POINTER_DOWN, pointer(0, 20, 30), pointer(1, 80, 70), index = 1)
        assertTrue(coalescer.offer(down)); assertTrue(coalescer.offer(joined))
        repeat(300) { i ->
            val next = event(LiveMultiPointerTracker.Action.MOVE,
                pointer(0, random.nextInt(100), random.nextInt(100)),
                pointer(1, random.nextInt(100), random.nextInt(100))).copy(timeMs = (i + 1).toLong())
            source += next
            assertTrue(coalescer.offer(next))
        }
        assertTrue(coalescer.flush())
        var previous = joined.pointers
        var previousTime = 0L
        for (output in sent.drop(2)) {
            val endpoints = previous + output.pointers
            val minX = endpoints.minOf { it.x }; val maxX = endpoints.maxOf { it.x }
            val minY = endpoints.minOf { it.y }; val maxY = endpoints.maxOf { it.y }
            source.filter { it.timeMs > previousTime && it.timeMs <= output.timeMs }.forEach { frame ->
                frame.pointers.forEachIndexed { index, pointer ->
                    assertTrue(pointer.x in minX..maxX && pointer.y in minY..maxY)
                    assertTrue(pointer.x in (minOf(previous[index].x, output.pointers[index].x) - 2)..(maxOf(previous[index].x, output.pointers[index].x) + 2))
                    assertTrue(pointer.y in (minOf(previous[index].y, output.pointers[index].y) - 2)..(maxOf(previous[index].y, output.pointers[index].y) + 2))
                }
            }
            previous = output.pointers; previousTime = output.timeMs
        }
        assertEquals(300L, previousTime)
    }

    @Test fun identitiesCannotChangeAndSendFailureStopsFurtherWork() {
        var sends = 0
        val coalescer = LiveMultiMoveCoalescer { ++sends < 2 }
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.DOWN, pointer(0, 0, 0))))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 1, 1))))
        assertFalse(coalescer.flush())
        assertFalse(coalescer.offer(event(LiveMultiPointerTracker.Action.UP, pointer(0, 1, 1))))
        val other = LiveMultiMoveCoalescer { true }
        assertTrue(other.offer(event(LiveMultiPointerTracker.Action.DOWN, pointer(0, 0, 0))))
        assertFalse(other.offer(event(LiveMultiPointerTracker.Action.MOVE, pointer(0, 1, 1).copy(trackingId = 999))))
    }
}
