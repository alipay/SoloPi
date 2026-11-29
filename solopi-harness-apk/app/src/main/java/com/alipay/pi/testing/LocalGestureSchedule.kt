package com.alipay.pi.testing

import com.alipay.pi.service.accessibility.PhoneActionSupport
import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint
import kotlin.math.roundToLong
import kotlin.math.roundToInt

/** Prepares a bounded, ordered legacy gesture schedule without performing input. */
internal object LocalGestureSchedule {
    internal data class Sample(val offsetMs: Long, val point: ScreenPoint)

    internal fun legacy(points: List<ScreenPoint>, durationMs: Long, width: Int, height: Int): List<Sample>? {
        if (PhoneActionSupport.validateGesture(points, durationMs, legacyTiming = true) != null ||
            !PhoneActionSupport.pointsWithinScreen(width, height, points)) return null
        // Code security: do not collapse distinct waypoints onto an indistinguishable timestamp.
        val waypointTimes = points.indices.map { (durationMs.toDouble() * it / points.lastIndex).roundToLong() }
        if (waypointTimes.zipWithNext().any { (a, b) -> a >= b }) return null
        val offsets = sortedSetOf<Long>()
        offsets.addAll(waypointTimes)
        val turnStops = mutableMapOf<Long, ScreenPoint>()
        for (index in 1 until points.lastIndex) {
            val a = points[index - 1]; val b = points[index]; val c = points[index + 1]
            val ax = (b.x - a.x).toLong(); val ay = (b.y - a.y).toLong()
            val bx = (c.x - b.x).toLong(); val by = (c.y - b.y).toLong()
            val turns = (ax != 0L || ay != 0L) && (bx != 0L || by != 0L) &&
                (ax * by != ay * bx || ax * bx + ay * by < 0)
            val before = waypointTimes[index] - 1
            if (turns && before > waypointTimes[index - 1]) {
                offsets.add(before)
                turnStops[before] = b
            }
        }
        var offset = 16L
        while (offset < durationMs) { offsets.add(offset); offset += 16L }
        return offsets.map { time ->
            val waypoint = waypointTimes.binarySearch(time)
            val point = turnStops[time] ?: if (waypoint >= 0) points[waypoint] else {
                val end = -waypoint - 1
                val start = end - 1
                val fraction = (time - waypointTimes[start]).toDouble() / (waypointTimes[end] - waypointTimes[start])
                val a = points[start]; val b = points[end]
                ScreenPoint((a.x + (b.x - a.x) * fraction).roundToInt(), (a.y + (b.y - a.y) * fraction).roundToInt())
            }
            Sample(time, point)
        }
    }
}
