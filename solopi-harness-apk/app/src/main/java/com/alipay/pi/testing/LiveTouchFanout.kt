package com.alipay.pi.testing

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface LiveTouchPeer : Closeable {
    val display: LiveInputSession.Display
    fun send(action: LiveInputSession.Action, x: Int, y: Int)
    fun checkActivity(digest: String)
    fun ping()
    fun stop(): Boolean
}

/** Per-peer ordered bounded queues; any peer failure terminates the entire session. */
internal class LiveTouchFanout(
    private val source: LiveInputSession.Display,
    private val peers: List<LiveTouchPeer>,
    private val onFailure: () -> Unit
) : Closeable {
    private sealed interface Frame {
        data class Touch(val action: LiveInputSession.Action, val x: Int, val y: Int) : Frame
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
    private val done = CountDownLatch(peers.size)
    private val queues = peers.map { ArrayBlockingQueue<Frame>(64) }

    init {
        peers.forEachIndexed { index, peer ->
            Thread({
                try {
                    while (true) {
                        val frame = queues[index].take()
                        if (failed.get()) break
                        if (cancelling.get() && frame != Frame.Stop) continue
                        when (frame) {
                            is Frame.Touch -> peer.send(frame.action, frame.x, frame.y)
                            is Frame.Check -> try { peer.checkActivity(frame.digest) } catch (error: Exception) {
                                fail()
                                throw error
                            } finally { frame.completed.countDown() }
                            Frame.Ping -> peer.ping()
                            Frame.Stop -> {
                                if (!peer.stop()) fail()
                                break
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    fail()
                } catch (_: Exception) { fail() } finally { done.countDown() }
            }, "live-touch-peer-$index").apply { isDaemon = true; start() }
        }
    }

    fun ping(): Boolean {
        val accepted = synchronized(lock) {
            if (!accepting || failed.get()) return false
            queues.all { it.remainingCapacity() > 0 } && queues.all { it.offer(Frame.Ping) }
        }
        if (!accepted) fail()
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
        if (!accepted) { fail(); return false }
        val checked = try { completed.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!checked || failed.get()) { fail(); return false }
        return true
    }

    fun offer(event: LiveTouchParser.Event): Boolean {
        val triple = when (event) {
            is LiveTouchParser.Event.Down -> Triple(LiveInputSession.Action.DOWN, event.x, event.y)
            is LiveTouchParser.Event.Move -> Triple(LiveInputSession.Action.MOVE, event.x, event.y)
            is LiveTouchParser.Event.Up -> Triple(LiveInputSession.Action.UP, event.x, event.y)
            LiveTouchParser.Event.Prepared -> return false
            LiveTouchParser.Event.Failure -> { fail(); return false }
        }
        val accepted = synchronized(lock) {
            if (!accepting || failed.get()) return false
            val mapped = peers.map { LiveTouchMapper.map(triple.second, triple.third, source, it.display) }
            mapped.all { it != null } && queues.all { it.remainingCapacity() > 0 } && peers.indices.all { index ->
                val point = requireNotNull(mapped[index])
                queues[index].offer(Frame.Touch(triple.first, point.x, point.y))
            }
        }
        if (!accepted) fail()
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
        if (!queued) { fail(); return false }
        val completed = try { done.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!completed) fail()
        return completed && !failed.get()
    }

    /** Discard queued motion and ask every peer to cancel its active touch. */
    fun cancelAndWait(timeoutMs: Long): Boolean {
        require(timeoutMs in 1..10_000)
        val queued = synchronized(lock) {
            if (!accepting || failed.get()) return false
            accepting = false
            cancelling.set(true)
            queues.forEach { it.clear() }
            queues.all { it.offer(Frame.Stop) }
        }
        if (!queued) { fail(); return false }
        val completed = try { done.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!completed) fail()
        return completed && !failed.get()
    }

    private fun fail() {
        if (!failed.compareAndSet(false, true)) return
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
            }, "live-abort-$index").apply { isDaemon = true; start() }
        }
        Thread({
            try { stopped.await(2_000, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            if (stopped.count > 0) peers.forEach { runCatching { it.close() } }
        }, "live-abort-timeout").apply { isDaemon = true; start() }
        onFailure()
    }

    override fun close() { fail() }
}
