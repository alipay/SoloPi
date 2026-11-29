package com.alipay.pi.testing

import com.alipay.pi.data.model.PerformanceSnapshot

/** Estimates counter increases only where two adjacent snapshots are comparable. */
internal object PerformanceCounterAggregation {
    fun observedJankyIncreases(reports: List<List<PerformanceSnapshot>>): Long? {
        var sum = 0L
        var comparable = false
        reports.forEach { samples ->
            var previous: PerformanceSnapshot? = null
            samples.forEach { current ->
                val janky = current.jankyFrames
                val total = current.totalFrames
                if (janky == null || total == null || janky < 0 || total < 0 || janky > total) {
                    previous = null
                } else {
                    previous?.let { before ->
                        val oldJanky = before.jankyFrames!!
                        val oldTotal = before.totalFrames!!
                        val jankDelta = janky.toLong() - oldJanky
                        val frameDelta = total.toLong() - oldTotal
                        if (current.timestampMs > before.timestampMs && jankDelta >= 0 && frameDelta >= jankDelta) {
                            sum += jankDelta
                            comparable = true
                        }
                    }
                    previous = current
                }
            }
        }
        return if (comparable) sum else null
    }
}
