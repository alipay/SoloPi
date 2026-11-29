package com.alipay.pi.testing

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Per-peer ordered bounded queues; any peer failure terminates the entire session. */
internal class LiveMultiTouchFanout(
    private val source: LiveInputSession.Display,
    private val peers: List<LiveMultiTouchPeer>,
    private val onFailure: () -> Unit
) : Closeable {
    private sealed interface Frame {
        data class Touch(val action: LiveMultiPointerTracker.Action, val index: Int, val pointers: List<LiveMultiPointerTracker.Pointer>) : Frame
        data class Check(val digest: String, val completed: CountDownLatch) : Frame
        data object Ping : Frame
        data object Stop : Frame
    }

    init {
        require(peers.size in 1..8)
        require(peers.all { LiveTouchMapper.map(0, 0, source, it.display) != null })
    }

    private val lock = Any()
    private val failed = AtomicBoolean(false)
    private val cancelling = AtomicBoolean(false)
    private var accepting = true
    @Volatile var failureReason: String? = null
        private set
    private val done = CountDownLatch(peers.size)
    private val queues = peers.map { ArrayBlockingQueue<Frame>(64) }

    init {
        peers.forEachIndexed { index, peer ->
            Thread({
                val timing = LiveMultiTiming()
                try {
                    while (true) {
                        val frame = queues[index].take()
                        if (failed.get()) break
                        if (cancelling.get() && frame != Frame.Stop) continue
                        when (frame) {
                            is Frame.Touch -> timing.measure(LiveMultiTiming.Stage.PEER_EXCHANGE) {
                                if (frame.action == LiveMultiPointerTracker.Action.MOVE) timing.mark(LiveMultiTiming.Stage.PEER_MOVE)
                                peer.send(frame.action, frame.index, frame.pointers)
                            }
                            is Frame.Check -> try { peer.checkActivity(frame.digest) } catch (error: Exception) {
                                fail("peer_activity")
                                throw error
                            } finally { frame.completed.countDown() }
                            Frame.Ping -> peer.ping()
                            Frame.Stop -> {
                                if (!peer.stop()) fail("peer_stop")
                                break
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    fail("interrupted")
                } catch (_: Exception) { fail("peer_exchange") } finally { timing.report(); done.countDown() }
            }, "live-multi-touch-peer-$index").apply { isDaemon = true; start() }
        }
    }

    fun ping(): Boolean {
        val accepted = synchronized(lock) {
            if (!accepting || failed.get()) return false
            queues.all { it.remainingCapacity() > 0 } && queues.all { it.offer(Frame.Ping) }
        }
        if (!accepted) fail("queue_full_or_invalid")
        return accepted
    }

    /** Every peer must confirm the same Activity before any DOWN is queued. */
    fun checkActivity(digest: String, timeoutMs: Long = 1_500): Boolean {
        if (!digest.matches(Regex("^[0-9a-f]{64}$")) || timeoutMs !in 1..5_000) return false
        val completed = CountDownLatch(peers.size)
        val accepted = synchronized(lock) {
            if (!accepting || failed.get()) return false
            queues.all { it.remainingCapacity() > 0 } && queues.all { it.offer(Frame.Check(digest, completed)) }
        }
        if (!accepted) { fail("queue_full"); return false }
        val checked = try { completed.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!checked || failed.get()) { fail("activity_timeout"); return false }
        return true
    }

    fun offer(event: LiveMultiPointerTracker.Event): Boolean {
        var reason = "queue_full"
        val accepted = synchronized(lock) {
            if (!accepting || failed.get()) return false
            if (event.pointers.size !in 1..2 || event.actionIndex !in event.pointers.indices) {
                reason = "invalid_event"
                false
            } else {
                val mapped = peers.map { peer ->
                    event.pointers.map { pointer ->
                        LiveTouchMapper.map(pointer.x, pointer.y, source, peer.display)?.let {
                            pointer.copy(x = it.x, y = it.y)
                        }
                    }
                }
                if (mapped.any { pointers -> pointers.any { it == null } }) {
                    reason = "unmappable_point"
                    false
                } else {
                    queues.all { it.remainingCapacity() > 0 } && peers.indices.all { index ->
                        queues[index].offer(Frame.Touch(event.action, event.actionIndex, mapped[index].map { requireNotNull(it) }))
                    }
                }
            }
        }
        if (!accepted) fail(reason)
        return accepted
    }

    /** Drains accepted frames and confirms STOP from every peer within the given timeout. */
    fun stopAndWait(timeoutMs: Long): Boolean {
        require(timeoutMs in 1..10_000)
        val queued = synchronized(lock) {
            if (!accepting || failed.get()) return false
            accepting = false
            queues.all { it.remainingCapacity() > 0 } && queues.all { it.offer(Frame.Stop) }
        }
        if (!queued) { fail("queue_full"); return false }
        val completed = try { done.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!completed) fail("stop_timeout")
        return completed && !failed.get()
    }

    /** Discard queued motion and ask every peer to cancel its active gesture. */
    fun cancelAndWait(timeoutMs: Long): Boolean {
        require(timeoutMs in 1..10_000)
        val queued = synchronized(lock) {
            if (!accepting || failed.get()) return false
            accepting = false
            cancelling.set(true)
            queues.forEach { it.clear() }
            queues.all { it.offer(Frame.Stop) }
        }
        if (!queued) { fail("queue_full"); return false }
        val completed = try { done.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!completed) fail("stop_timeout")
        return completed && !failed.get()
    }

    private fun fail(reason: String) {
        if (!failed.compareAndSet(false, true)) return
        failureReason = reason
        synchronized(lock) {
            accepting = false
            cancelling.set(true)
            queues.forEach { it.clear(); it.offer(Frame.Stop) }
        }
        val stopped = CountDownLatch(peers.size)
        peers.forEachIndexed { index, peer ->
            Thread({
                try { runCatching { peer.stop() } }
                finally { runCatching { peer.close() }; stopped.countDown() }
            }, "live-multi-abort-$index").apply { isDaemon = true; start() }
        }
        Thread({
            try { stopped.await(2_000, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            if (stopped.count > 0) peers.forEach { runCatching { it.close() } }
        }, "live-multi-abort-timeout").apply { isDaemon = true; start() }
        onFailure()
    }

    override fun close() { fail("closed") }
}
