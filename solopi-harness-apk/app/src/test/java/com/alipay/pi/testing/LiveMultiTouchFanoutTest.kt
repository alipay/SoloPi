package com.alipay.pi.testing

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LiveMultiTouchFanoutTest {
    private val source = LiveInputSession.Display(101, 201, 0)
    private val p0 = LiveMultiPointerTracker.Pointer(0, 0, 10, 50, 100)
    private val p1 = LiveMultiPointerTracker.Pointer(1, 1, 11, 75, 150)
    private fun event(action: LiveMultiPointerTracker.Action, index: Int, vararg pointers: LiveMultiPointerTracker.Pointer) =
        LiveMultiPointerTracker.Event(action, index, pointers.toList(), 1, 2)

    private class Peer(override val display: LiveInputSession.Display, val reject: Boolean = false) : LiveMultiTouchPeer {
        val events = Collections.synchronizedList(mutableListOf<Triple<LiveMultiPointerTracker.Action, Int, List<LiveMultiPointerTracker.Pointer>>>())
        val stopped = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        @Volatile var closed = false
        override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) {
            check(!closed && !(reject && action == LiveMultiPointerTracker.Action.POINTER_DOWN))
            events += Triple(action, index, pointers)
        }
        override fun checkActivity(digest: String) { check(!closed) }
        override fun ping() { check(!closed) }
        override fun stop(): Boolean { stopped.countDown(); closed = true; return true }
        override fun close() { closed = true; closedLatch.countDown() }
    }

    @Test fun mapsBothPointersAndPreservesTransitionsOnEveryPeer() {
        val a = Peer(source)
        val b = Peer(LiveInputSession.Display(201, 401, 0))
        val fanout = LiveMultiTouchFanout(source, listOf(a, b), { error("unexpected failure") })
        assertTrue(fanout.checkActivity("a".repeat(64)))
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)))
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, p0, p1)))
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.POINTER_UP, 0, p0, p1)))
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.UP, 0, p1)))
        assertTrue(fanout.stopAndWait(2_000))
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN, LiveMultiPointerTracker.Action.POINTER_DOWN, LiveMultiPointerTracker.Action.POINTER_UP, LiveMultiPointerTracker.Action.UP), a.events.map { it.first })
        assertEquals(listOf(0, 1, 0, 0), b.events.map { it.second })
        assertEquals(listOf(p0.copy(x = 100, y = 200), p1.copy(x = 150, y = 300)), b.events[1].third)
    }

    @Test fun highFrequencyWobbleReachesSlowPeerWithoutSaturatingQueue() {
        val events = Collections.synchronizedList(mutableListOf<LiveMultiPointerTracker.Action>())
        val failed = CountDownLatch(1)
        val slow = object : LiveMultiTouchPeer {
            override val display = source
            override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) {
                Thread.sleep(10)
                events += action
            }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop() = true
            override fun close() { }
        }
        val fanout = LiveMultiTouchFanout(source, listOf(slow), { failed.countDown() })
        val coalescer = LiveMultiMoveCoalescer(fanout::offer)
        val left = p0.copy(x = 20, y = 50); val right = p1.copy(x = 80, y = 150)
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, left)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, left, right)))
        repeat(400) { index ->
            val first = left.copy(x = 30 + index % 3)
            val second = right.copy(x = 70 - index % 3)
            assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, first, second)))
            if (index % 20 == 19) assertTrue(coalescer.flush())
        }
        val lastFirst = left.copy(x = 30); val lastSecond = right.copy(x = 70)
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.POINTER_UP, 1, lastFirst, lastSecond)))
        assertTrue(coalescer.offer(event(LiveMultiPointerTracker.Action.UP, 0, lastFirst)))
        assertTrue(fanout.stopAndWait(5_000))
        assertFalse(failed.await(50, TimeUnit.MILLISECONDS))
        assertEquals(LiveMultiPointerTracker.Action.DOWN, events.first())
        assertEquals(LiveMultiPointerTracker.Action.UP, events.last())
        val forwardedMoves = events.count { it == LiveMultiPointerTracker.Action.MOVE }
        assertTrue("Expected substantial reduction without dropping boundary frames", forwardedMoves in 20..63)
    }

    @Test fun peerFailureClosesAllAndRejectsFurtherEvents() {
        val a = Peer(source); val b = Peer(source, reject = true); val failed = CountDownLatch(1)
        val fanout = LiveMultiTouchFanout(source, listOf(a, b), { failed.countDown() })
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)))
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, p0, p1)))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertTrue(a.stopped.await(2, TimeUnit.SECONDS))
        assertTrue(a.closedLatch.await(2, TimeUnit.SECONDS))
        assertTrue(b.closedLatch.await(2, TimeUnit.SECONDS))
        assertTrue(a.closed && b.closed)
        assertFalse(fanout.offer(event(LiveMultiPointerTracker.Action.UP, 0, p0)))
    }

    @Test fun cancellationDropsQueuedMotionAndConfirmsPeerStop() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val stopped = CountDownLatch(1)
        val actions = Collections.synchronizedList(mutableListOf<LiveMultiPointerTracker.Action>())
        val peer = object : LiveMultiTouchPeer {
            override val display = source
            override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) {
                actions += action
                entered.countDown()
                assertTrue(release.await(2, TimeUnit.SECONDS))
            }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop(): Boolean { stopped.countDown(); return true }
            override fun close() { release.countDown() }
        }
        val fanout = LiveMultiTouchFanout(source, listOf(peer), { })
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, p0.copy(x = 60))))
        val result = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val worker = Thread { result.set(fanout.cancelAndWait(2_000)) }.apply { start() }
        val cancelling = fanout.javaClass.getDeclaredField("cancelling").apply { isAccessible = true }
            .get(fanout) as java.util.concurrent.atomic.AtomicBoolean
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (!cancelling.get() && System.nanoTime() < deadline) Thread.yield()
        assertTrue(cancelling.get())
        assertFalse(fanout.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, p0.copy(x = 61))))
        release.countDown()
        worker.join(3_000)
        assertEquals(true, result.get())
        assertTrue(stopped.await(1, TimeUnit.SECONDS))
        assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN), actions)
    }

    @Test fun cancellationWithoutStopConfirmationRemainsUnconfirmed() {
        val failed = CountDownLatch(1)
        val peer = object : LiveMultiTouchPeer {
            override val display = source
            override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) { }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop() = false
            override fun close() { }
        }
        val fanout = LiveMultiTouchFanout(source, listOf(peer), { failed.countDown() })
        assertFalse(fanout.cancelAndWait(2_000))
        assertTrue(failed.await(1, TimeUnit.SECONDS))
        assertEquals("peer_stop", fanout.failureReason)
    }

    @Test fun failedPeerDoesNotPreventHealthyPeerStopAndBlockedPeerIsClosed() {
        val healthy = Peer(source)
        val blockedStop = CountDownLatch(1)
        val closeCalled = CountDownLatch(1)
        val blocked = object : LiveMultiTouchPeer {
            override val display = source
            override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) { }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop(): Boolean { blockedStop.await(); return false }
            override fun close() { closeCalled.countDown(); blockedStop.countDown() }
        }
        val failed = CountDownLatch(1)
        val fanout = LiveMultiTouchFanout(source, listOf(healthy, blocked), { failed.countDown() })
        assertFalse(fanout.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, p0.copy(x = 101))))
        assertTrue(failed.await(1, TimeUnit.SECONDS))
        assertTrue(healthy.stopped.await(1, TimeUnit.SECONDS))
        assertTrue(closeCalled.await(4, TimeUnit.SECONDS))
        assertEquals("unmappable_point", fanout.failureReason)
        assertFalse(fanout.cancelAndWait(1_000))
    }

    @Test fun fullQueueFailsClosed() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val failed = CountDownLatch(1)
        val slow = object : LiveMultiTouchPeer {
            override val display = source
            override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) { entered.countDown(); release.await() }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop() = true
            override fun close() { release.countDown() }
        }
        val fanout = LiveMultiTouchFanout(source, listOf(slow), { failed.countDown() })
        assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, p0)))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        repeat(64) { assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, p0))) }
        assertFalse(fanout.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, p0)))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals("queue_full", fanout.failureReason)
    }

    @Test fun invalidCoordinateFailsAllPeersBeforeDelivery() {
        val peer = Peer(source); val failed = CountDownLatch(1)
        val fanout = LiveMultiTouchFanout(source, listOf(peer), { failed.countDown() })
        assertFalse(fanout.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, p0.copy(x = 101))))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertTrue(peer.events.isEmpty())
        assertEquals("unmappable_point", fanout.failureReason)
    }
}
