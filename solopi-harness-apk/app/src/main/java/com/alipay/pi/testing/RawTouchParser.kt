package com.alipay.pi.testing

import kotlin.math.roundToInt

/** Parses one explicitly selected protocol-B touchscreen. Raw input must not be logged. */
internal class RawTouchParser(
    private val device: String,
    private val xAxis: IntRange,
    private val yAxis: IntRange,
    private val naturalWidth: Int,
    private val naturalHeight: Int,
    private val rotation: Int,
    private val coordinateMapper: RawTouchCoordinateMapper? = null
) {
    data class Point(val x: Int, val y: Int)
    data class Gesture(
        val points: List<Point>,
        val durationMs: Long,
        val startedAtUptimeMs: Long = 0L,
        // Bounding corners of every observed point, including points removed from the replay path.
        val windowCheckPoints: List<Point> = points,
        // Null means that a bounded, strictly ordered timeline could not be retained.
        val timeline: List<RawTouchTimeline.Sample>? = null
    )

    init {
        require(Regex("/dev/input/event[0-9]+").matches(device))
        require(xAxis.first < xAxis.last && yAxis.first < yAxis.last)
        require(naturalWidth > 1 && naturalHeight > 1 && rotation in 0..3)
    }

    private var slot = 0
    private val active = mutableSetOf<Int>()
    private var startMs: Long? = null
    private var lastMs: Long? = null
    private var x: Int? = null
    private var y: Int? = null
    private val slotX = mutableMapOf<Int, Int>()
    private val slotY = mutableMapOf<Int, Int>()
    private var invalid = false
    private var incompleteStart = false
    var lostSynchronization: Boolean = false
        private set
    var rejectedGestures: Long = 0
        private set
    private val points = mutableListOf<Point>()
    private val timeline = mutableListOf<RawTouchTimeline.Sample>()
    private var timelineUnavailable = false
    private var minX = Int.MAX_VALUE
    private var minY = Int.MAX_VALUE
    private var maxX = Int.MIN_VALUE
    private var maxY = Int.MIN_VALUE

    /** Returns a path only when the final contact is released on SYN_REPORT. */
    fun accept(line: String): Gesture? {
        if (lostSynchronization) return null
        if (line.length > 512) { invalidate(); return null }
        val match = EVENT.matchEntire(line.trim()) ?: run {
            if (startMs != null && (line.contains("$device:") || line.trimStart().startsWith("["))) invalidate()
            return null
        }
        if (match.groupValues[3].isNotEmpty() && match.groupValues[3] != device) return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return null
        val fraction = match.groupValues[2].padEnd(6, '0').take(6).toLongOrNull() ?: return null
        if (seconds > Long.MAX_VALUE / 1000 - 1) { invalidate(); return null }
        val time = seconds * 1000 + fraction / 1000
        val type = match.groupValues[4]
        val code = match.groupValues[5]
        val value = match.groupValues[6]
        if (startMs != null && (time < (lastMs ?: time) || time - startMs!! > MAX_DURATION_MS)) invalid = true
        lastMs = time
        when {
            type == "EV_ABS" && code == "ABS_MT_SLOT" -> {
                slot = hex(value)?.takeIf { it in 0..31 }?.toInt() ?: run { invalidate(); return null }
            }
            type == "EV_ABS" && code == "ABS_MT_TRACKING_ID" -> {
                val tracking = hex(value) ?: run { invalidate(); return null }
                if (tracking == 0xffffffffL) {
                    if (active.size == 1 && active.contains(slot) && x != null && y != null && !invalid && !incompleteStart) {
                        val mapped = map(x!!, y!!)
                        if (mapped == null) invalid = true else addPoint(mapped, time)
                    }
                    if (!active.remove(slot)) invalid = true
                } else {
                    if (active.isEmpty() && startMs == null) {
                        startMs = time
                        x = slotX[slot]
                        y = slotY[slot]
                    } else if (active.isEmpty()) {
                        // A new contact before SYN_REPORT is not the same gesture.
                        invalid = true
                    }
                    if (!active.add(slot) || active.size > 1) invalid = true
                }
            }
            type == "EV_ABS" && code == "ABS_MT_POSITION_X" -> {
                val position = hex(value)?.toInt()?.takeIf { it in xAxis }
                if (position == null) slotX.remove(slot) else slotX[slot] = position
                if (active.contains(slot)) {
                    x = position
                    if (position == null) invalid = true
                }
            }
            type == "EV_ABS" && code == "ABS_MT_POSITION_Y" -> {
                val position = hex(value)?.toInt()?.takeIf { it in yAxis }
                if (position == null) slotY.remove(slot) else slotY[slot] = position
                if (active.contains(slot)) {
                    y = position
                    if (position == null) invalid = true
                }
            }
            type == "EV_SYN" && code == "SYN_DROPPED" -> {
                lostSynchronization = true
                slotX.clear(); slotY.clear(); reset()
                return null
            }
            type == "EV_SYN" && code == "SYN_REPORT" && startMs != null -> {
                if (active.isNotEmpty() && (x == null || y == null)) incompleteStart = true
                if (active.isNotEmpty() && x != null && y != null && !invalid && !incompleteStart) {
                    val mapped = map(x!!, y!!)
                    if (mapped == null) invalid = true else addPoint(mapped, time)
                }
                if (active.isEmpty()) {
                    val result = if (!invalid && !incompleteStart && points.isNotEmpty()) {
                        val duration = time - startMs!!
                        val lastPoint = points.last()
                        addTimelinePoint(lastPoint, duration)
                        Gesture(points.toList(), duration, startMs!!,
                            listOf(Point(minX, minY), Point(maxX, maxY)),
                            timeline.takeUnless { timelineUnavailable }?.toList())
                    } else null
                    if (result == null) rejectedGestures++
                    reset()
                    return result
                }
            }
        }
        return null
    }

    private fun map(rawX: Int, rawY: Int): Point? {
        if (coordinateMapper != null) return coordinateMapper.map(rawX, rawY)
        val nx = ((rawX.toDouble() - xAxis.first) / (xAxis.last.toDouble() - xAxis.first) * (naturalWidth - 1)).roundToInt()
        val ny = ((rawY.toDouble() - yAxis.first) / (yAxis.last.toDouble() - yAxis.first) * (naturalHeight - 1)).roundToInt()
        return when (rotation) {
            0 -> Point(nx, ny)
            1 -> Point(ny, naturalWidth - 1 - nx)
            2 -> Point(naturalWidth - 1 - nx, naturalHeight - 1 - ny)
            else -> Point(naturalHeight - 1 - ny, nx)
        }
    }

    private fun addPoint(point: Point, timeMs: Long) {
        // Code security: window checks must include points discarded from the bounded replay path.
        minX = minOf(minX, point.x); minY = minOf(minY, point.y)
        maxX = maxOf(maxX, point.x); maxY = maxOf(maxY, point.y)
        addTimelinePoint(point, timeMs - (startMs ?: timeMs))
        if (points.lastOrNull() == point) return
        if (points.size == MAX_POINTS) {
            for (i in MAX_POINTS - 2 downTo 2 step 2) points.removeAt(i)
        }
        points.add(point)
    }

    private fun addTimelinePoint(point: Point, offsetMs: Long) {
        if (timelineUnavailable) return
        // The initial position is not observable until the first complete frame.
        if (timeline.isEmpty() && offsetMs > 16) { timelineUnavailable = true; return }
        if (timeline.isEmpty() && offsetMs > 0) timeline.add(RawTouchTimeline.Sample(0, point.x, point.y))
        val sample = RawTouchTimeline.Sample(offsetMs, point.x, point.y)
        val last = timeline.lastOrNull()
        if (last?.offsetMs == offsetMs) {
            if (last != sample) { timelineUnavailable = true; timeline.clear() }
            return
        }
        if (offsetMs < 0 || last != null && offsetMs < last.offsetMs || timeline.size >= 4096) {
            timelineUnavailable = true; timeline.clear(); return
        }
        // In a quiet input stream, keep the last observed position until shortly before
        // the next changed frame instead of spreading that change across the whole gap.
        if (last != null && (last.x != point.x || last.y != point.y) && offsetMs - last.offsetMs > 48L) {
            if (timeline.size >= 4095) { timelineUnavailable = true; timeline.clear(); return }
            timeline.add(last.copy(offsetMs = offsetMs - 16L))
        }
        timeline.add(sample)
    }

    private fun invalidate() { invalid = true }
    private fun reset() {
        if (invalid) { slotX.clear(); slotY.clear() }
        active.clear(); startMs = null; lastMs = null; x = null; y = null; invalid = false; incompleteStart = false; points.clear()
        timeline.clear(); timelineUnavailable = false
        minX = Int.MAX_VALUE; minY = Int.MAX_VALUE; maxX = Int.MIN_VALUE; maxY = Int.MIN_VALUE
    }

    private fun hex(value: String): Long? = value.toLongOrNull(16)?.takeIf { it in 0..0xffffffffL }

    private companion object {
        const val MAX_POINTS = 32
        const val MAX_DURATION_MS = 30_000L
        val EVENT = Regex("""\[\s*(\d+)\.(\d{1,6})]\s+(?:(/dev/input/event\d+):\s+)?(EV_\w+)\s+(\w+)\s+(\w+)""")
    }
}
