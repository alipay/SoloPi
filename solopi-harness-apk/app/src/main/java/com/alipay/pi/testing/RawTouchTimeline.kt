package com.alipay.pi.testing

import kotlin.math.hypot

/** Bounded spatiotemporal simplification for recorded single-pointer trajectories. */
internal object RawTouchTimeline {
    data class Sample(val offsetMs: Long, val x: Int, val y: Int)

    /** Returns null when the path cannot be represented within the supplied error and size bounds. */
    fun simplify(samples: List<Sample>, width: Int, height: Int, maxPoints: Int, maxErrorPx: Double): List<Sample>? {
        if (width !in 2..16384 || height !in 2..16384 || maxPoints !in 2..512 ||
            !maxErrorPx.isFinite() || maxErrorPx < 0 || samples.size !in 2..4096 ||
            samples.first().offsetMs != 0L || samples.last().offsetMs !in 1..30_000 ||
            samples.any { it.x !in 0 until width || it.y !in 0 until height } ||
            samples.zipWithNext().any { (a, b) -> a.offsetMs >= b.offsetMs }) return null

        val retained = BooleanArray(samples.size)
        retained[0] = true; retained[samples.lastIndex] = true
        val pending = java.util.ArrayDeque<Pair<Int, Int>>()
        pending.add(0 to samples.lastIndex)
        var count = 2
        while (pending.isNotEmpty()) {
            val (first, last) = pending.removeLast()
            val start = samples[first]; val end = samples[last]
            var worst = maxErrorPx
            var worstIndex = -1
            for (index in first + 1 until last) {
                val sample = samples[index]
                val fraction = (sample.offsetMs - start.offsetMs).toDouble() / (end.offsetMs - start.offsetMs)
                val x = start.x + (end.x - start.x) * fraction
                val y = start.y + (end.y - start.y) * fraction
                val error = hypot(sample.x - x, sample.y - y)
                if (error > worst) { worst = error; worstIndex = index }
            }
            if (worstIndex >= 0) {
                if (++count > maxPoints) return null
                retained[worstIndex] = true
                pending.add(first to worstIndex); pending.add(worstIndex to last)
            }
        }
        return samples.filterIndexed { index, _ -> retained[index] }
    }
}
