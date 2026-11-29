package com.alipay.pi.testing

import android.util.Log
import com.alipay.pi.BuildConfig

/** Debug-only aggregate timings; never records event contents or coordinates. */
internal class LiveMultiTiming {
    enum class Stage { INPUT_MOVE, INGRESS_MOVE, GUARDED_MOVE, PEER_MOVE, SOURCE_GUARD, PEER_EXCHANGE, PEER_ACTIVITY, PEER_WINDOW, PEER_INJECT }
    private data class Stats(var count: Long = 0, var totalMs: Long = 0, var maxMs: Long = 0)
    private val stats = mutableMapOf<Stage, Stats>()
    private val lastMark = mutableMapOf<Stage, Long>()

    fun mark(stage: Stage) {
        if (!BuildConfig.DEBUG) return
        val now = System.nanoTime()
        synchronized(stats) {
            val previous = lastMark.put(stage, now) ?: return
            val elapsed = ((now - previous) / 1_000_000).coerceAtLeast(0)
            val entry = stats.getOrPut(stage) { Stats() }
            entry.count++
            entry.totalMs += elapsed
            entry.maxMs = maxOf(entry.maxMs, elapsed)
        }
    }

    fun <T> measure(stage: Stage, block: () -> T): T {
        if (!BuildConfig.DEBUG) return block()
        val start = System.nanoTime()
        try { return block() } finally {
            val elapsed = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(0)
            synchronized(stats) {
                val entry = stats.getOrPut(stage) { Stats() }
                entry.count++
                entry.totalMs += elapsed
                entry.maxMs = maxOf(entry.maxMs, elapsed)
            }
        }
    }

    fun report() {
        if (!BuildConfig.DEBUG) return
        synchronized(stats) {
            stats.forEach { (stage, value) ->
                runCatching { Log.i("LiveMultiTiming", "stage=$stage count=${value.count} total_ms=${value.totalMs} max_ms=${value.maxMs}") }
            }
            stats.clear()
            lastMark.clear()
        }
    }
}
