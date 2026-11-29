package com.alipay.pi.testing

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Semaphore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTouchFanoutTest {
    private class Peer(override val display: LiveInputSession.Display, val failOnMove: Boolean = false) : LiveTouchPeer {
        val events = Collections.synchronizedList(mutableListOf<Triple<LiveInputSession.Action, Int, Int>>())
        val stopped = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        @Volatile var closed = false
        override fun send(action: LiveInputSession.Action, x: Int, y: Int) {
            check(!closed)
            if (failOnMove && action == LiveInputSession.Action.MOVE) error("simulated failure")
            events += Triple(action, x, y)
        }
        override fun stop(): Boolean { stopped.countDown(); closed = true; return true }
        override fun ping() { check(!closed) }
        override fun checkActivity(digest: String) { check(!closed) }
        override fun close() { closed = true; closedLatch.countDown() }
    }

    private val source = LiveInputSession.Display(101, 201, 0)

    @Test fun forwardsInOrderToBothPeersAndConfirmsStop() {
        val a = Peer(source)
        val b = Peer(LiveInputSession.Display(201, 401, 0))
        val failed = CountDownLatch(1)
        val fanout = LiveTouchFanout(source, listOf(a, b), { failed.countDown() })
        assertTrue(fanout.offer(LiveTouchParser.Event.Down(50, 100, 1)))
        assertTrue(fanout.offer(LiveTouchParser.Event.Move(60, 120, 2)))
        assertTrue(fanout.offer(LiveTouchParser.Event.Up(60, 120, 3)))
        assertTrue(fanout.stopAndWait(2_000))
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.MOVE, LiveInputSession.Action.UP), a.events.map { it.first })
        assertEquals(Triple(LiveInputSession.Action.DOWN, 100, 200), b.events.first())
        assertEquals(Triple(LiveInputSession.Action.UP, 120, 240), b.events.last())
        assertFalse(failed.await(100, TimeUnit.MILLISECONDS))
    }

    @Test fun peerFailureStopsOtherPeersAndRejectsFurtherInput() {
        val a = Peer(source)
        val b = Peer(source, failOnMove = true)
        val failed = CountDownLatch(1)
        val fanout = LiveTouchFanout(source, listOf(a, b), { failed.countDown() })
        assertTrue(fanout.offer(LiveTouchParser.Event.Down(50, 100, 1)))
        assertTrue(fanout.offer(LiveTouchParser.Event.Move(60, 120, 2)))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertTrue(a.stopped.await(2, TimeUnit.SECONDS))
        assertTrue(a.closedLatch.await(2, TimeUnit.SECONDS))
        assertTrue(b.closedLatch.await(2, TimeUnit.SECONDS))
        assertTrue(a.closed && b.closed)
        assertFalse(fanout.offer(LiveTouchParser.Event.Up(60, 120, 3)))
        assertFalse(fanout.stopAndWait(100))
    }

    @Test fun cancellationDropsQueuedEventsAndConfirmsStop() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val stopped = CountDownLatch(1)
        val actions = Collections.synchronizedList(mutableListOf<LiveInputSession.Action>())
        val peer = object : LiveTouchPeer {
            override val display = source
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) {
                actions += action; entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS))
            }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop(): Boolean { stopped.countDown(); return true }
            override fun close() { release.countDown() }
        }
        val fanout = LiveTouchFanout(source, listOf(peer), { })
        assertTrue(fanout.offer(LiveTouchParser.Event.Down(50, 100, 1)))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(fanout.offer(LiveTouchParser.Event.Move(60, 120, 2)))
        val result = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val worker = Thread { result.set(fanout.cancelAndWait(2_000)) }.apply { start() }
        val cancelling = fanout.javaClass.getDeclaredField("cancelling").apply { isAccessible = true }
            .get(fanout) as java.util.concurrent.atomic.AtomicBoolean
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (!cancelling.get() && System.nanoTime() < deadline) Thread.yield()
        assertTrue(cancelling.get())
        release.countDown(); worker.join(3_000)
        assertEquals(true, result.get())
        assertTrue(stopped.await(1, TimeUnit.SECONDS))
        assertEquals(listOf(LiveInputSession.Action.DOWN), actions)
    }

    @Test fun cancellationWithoutPeerConfirmationReturnsFalse() {
        val peer = object : LiveTouchPeer {
            override val display = source
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) { }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop() = false
            override fun close() { }
        }
        val failed = CountDownLatch(1)
        val fanout = LiveTouchFanout(source, listOf(peer), { failed.countDown() })
        assertFalse(fanout.cancelAndWait(2_000))
        assertTrue(failed.await(1, TimeUnit.SECONDS))
    }

    @Test fun fullQueueFailsClosedInsteadOfDroppingTouchFrames() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val peer = object : LiveTouchPeer {
            override val display = source
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) { entered.countDown(); release.await() }
            override fun stop() = true
            override fun ping() { }
            override fun checkActivity(digest: String) { }
            override fun close() { release.countDown() }
        }
        val fanout = LiveTouchFanout(source, listOf(peer), { failed.countDown() })
        assertTrue(fanout.offer(LiveTouchParser.Event.Down(50, 100, 1)))
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        repeat(64) { assertTrue(fanout.offer(LiveTouchParser.Event.Move(50, 100, 2))) }
        assertFalse(fanout.offer(LiveTouchParser.Event.Move(50, 100, 3)))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
    }

    @Test fun activityMismatchFailsBeforeAnyPeerReceivesDown() {
        val good = Peer(source)
        val failed = CountDownLatch(1)
        val bad = object : LiveTouchPeer {
            override val display = source
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) = error("must not inject")
            override fun checkActivity(digest: String) = error("different activity")
            override fun ping() { }
            override fun stop() = true
            override fun close() { }
        }
        val fanout = LiveTouchFanout(source, listOf(good, bad), { failed.countDown() })
        assertFalse(fanout.checkActivity("a".repeat(64)))
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertTrue(good.events.isEmpty())
        assertFalse(fanout.offer(LiveTouchParser.Event.Down(50, 100, 1)))
    }

    @Test fun saturatedPeerDoesNotReceivePartialNewFrameOnOtherPeer() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val delivered = Semaphore(0)
        val good = Peer(source)
        val counted = object : LiveTouchPeer by good {
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) { good.send(action, x, y); delivered.release() }
        }
        val slow = object : LiveTouchPeer {
            override val display = source
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) { entered.countDown(); release.await() }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop() = true
            override fun close() { release.countDown() }
        }
        val fanout = LiveTouchFanout(source, listOf(counted, slow), {})
        try {
            assertTrue(fanout.offer(LiveTouchParser.Event.Down(10, 10, 1)))
            assertTrue(entered.await(2, TimeUnit.SECONDS)); assertTrue(delivered.tryAcquire(2, TimeUnit.SECONDS))
            repeat(64) {
                assertTrue(fanout.offer(LiveTouchParser.Event.Move(20, 20, 2)))
                assertTrue(delivered.tryAcquire(2, TimeUnit.SECONDS))
            }
            assertFalse(fanout.offer(LiveTouchParser.Event.Move(77, 77, 3)))
            assertFalse(good.events.any { it.second == 77 && it.third == 77 })
        } finally { release.countDown(); fanout.close() }
    }
}
