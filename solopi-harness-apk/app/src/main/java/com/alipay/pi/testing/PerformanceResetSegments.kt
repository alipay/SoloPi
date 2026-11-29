package com.alipay.pi.testing

import com.alipay.pi.data.db.PerformanceResetEventEntity
import com.alipay.pi.data.model.PerformanceSnapshot

/** Splits a metric's samples at committed reset boundaries without changing old samples. */
internal object PerformanceResetSegments {
    data class Point(val sample: PerformanceSnapshot, val epoch: Int, val beginsEpoch: Boolean)

    fun split(samples: List<PerformanceSnapshot>, events: List<PerformanceResetEventEntity>, metric: String): List<Point>? {
        require(metric == "Network" || metric == "Battery")
        val selected = samples.filter { it.metricKey == null || it.metricKey == metric }
        val resets = events.filter { it.metric == metric }.sortedWith(compareBy({ it.afterSampleId }, { it.id }))
        if (resets.isEmpty()) return selected.sortedBy { it.timestampMs }.map { Point(it, 0, false) }
        if (resets.any { it.afterSampleId < 0 } || selected.any { it.sampleId == null || it.sampleId <= 0 } ||
            selected.map { it.sampleId }.distinct().size != selected.size) return null
        var eventIndex = 0
        var epoch = 0
        return selected.sortedBy { it.sampleId }.map { sample ->
            val id = requireNotNull(sample.sampleId)
            val oldEpoch = epoch
            while (eventIndex < resets.size && resets[eventIndex].afterSampleId < id) {
                eventIndex++
                epoch++
            }
            Point(sample, epoch, epoch != oldEpoch)
        }
    }

    data class Value(val point: Point, val value: Double?)

    fun averages(points: List<Point>, extract: (PerformanceSnapshot) -> Float?): List<Value> {
        var count = 0L
        var mean = 0.0
        var previousEpoch: Int? = null
        return points.map { point ->
            if (point.epoch != previousEpoch) { count = 0; mean = 0.0; previousEpoch = point.epoch }
            val value = extract(point.sample)?.takeIf(Float::isFinite)
            if (value == null) Value(point, null) else {
                count++
                mean += (value.toDouble() - mean) / count
                Value(point, mean)
            }
        }
    }

    fun cumulativeBytes(points: List<Point>, extract: (PerformanceSnapshot) -> Long?): List<Value> {
        var baseline: Long? = null
        var previous: Long? = null
        var broken = false
        var previousEpoch: Int? = null
        return points.map { point ->
            if (point.epoch != previousEpoch) {
                baseline = null; previous = null; broken = false; previousEpoch = point.epoch
            }
            val current = extract(point.sample)?.takeIf { it >= 0 }
            if (current == null) {
                if (previous != null) broken = true
                Value(point, null)
            } else if (broken) Value(point, null) else {
                if (previous?.let { current < it } == true) broken = true
                previous = current
                if (broken) Value(point, null) else {
                    if (baseline == null) baseline = current
                    Value(point, (current - requireNotNull(baseline)).toDouble())
                }
            }
        }
    }

    fun cumulativeFloats(points: List<Point>, extract: (PerformanceSnapshot) -> Float?): List<Value> {
        var baseline: Float? = null
        var previous: Float? = null
        var broken = false
        var previousEpoch: Int? = null
        return points.map { point ->
            if (point.epoch != previousEpoch) {
                baseline = null; previous = null; broken = false; previousEpoch = point.epoch
            }
            val current = extract(point.sample)?.takeIf { it.isFinite() && it >= 0f }
            if (current == null) {
                if (previous != null) broken = true
                Value(point, null)
            } else if (broken) Value(point, null) else {
                if (previous?.let { current < it } == true) broken = true
                previous = current
                if (broken) Value(point, null) else {
                    if (baseline == null) baseline = current
                    Value(point, current.toDouble() - requireNotNull(baseline).toDouble())
                }
            }
        }
    }
}
