package com.alipay.pi.testing

import kotlin.math.roundToInt

/** A single direct protocol-B device. Callers must stop all peers on Failure or stream loss. */
internal class LiveTouchParser(
    private val device: RawTouchDeviceDiscovery.Device,
    private val naturalWidth: Int,
    private val naturalHeight: Int,
    private val rotation: Int,
    requirePreparation: Boolean = false,
    private val coordinateMapper: RawTouchCoordinateMapper? = null
) {
    sealed interface Event {
        data object Prepared : Event
        data class Down(val x: Int, val y: Int, val timeMs: Long) : Event
        data class Move(val x: Int, val y: Int, val timeMs: Long) : Event
        data class Up(val x: Int, val y: Int, val timeMs: Long) : Event
        data object Failure : Event
    }

    init {
        require(Regex("/dev/input/event[0-9]+").matches(device.path))
        require(device.xAxis.first < device.xAxis.last && device.yAxis.first < device.yAxis.last)
        require(naturalWidth > 1 && naturalHeight > 1 && rotation in 0..3)
    }

    private var slot = 0
    private val active = mutableSetOf<Int>()
    private val slotX = mutableMapOf<Int, Int>()
    private val slotY = mutableMapOf<Int, Int>()
    private var currentSlot: Int? = null
    private var startedMs: Long? = null
    private var lastTimeMs: Long? = null
    private var lastPoint: Pair<Int, Int>? = null
    private var deliveredDown = false
    private var finished = false
    private var preparing = requirePreparation
    private var preparationX: Int? = null
    private var preparationY: Int? = null
    private var preparationXChanged = false
    private var preparationYChanged = false
    private var preparationXSeen = false
    private var preparationYSeen = false
    private var releasedX: Int? = null
    private var releasedY: Int? = null

    /** Emits the first down and subsequent moves on SYN_REPORT, without waiting for release. */
    fun accept(line: String): Event? {
        if (finished) return null
        if (line.length > 512) return fail()
        val match = EVENT.matchEntire(line.trim()) ?: return if (line.contains("${device.path}:") || line.trimStart().startsWith("[")) fail() else null
        if (match.groupValues[3].isNotEmpty() && match.groupValues[3] != device.path) return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return fail()
        val fraction = match.groupValues[2].padEnd(6, '0').take(6).toLongOrNull() ?: return fail()
        if (seconds > Long.MAX_VALUE / 1000 - 1) return fail()
        val time = seconds * 1000 + fraction / 1000
        if (lastTimeMs != null && time < lastTimeMs!!) return fail()
        lastTimeMs = time
        if (startedMs != null && time - startedMs!! > 30_000) return fail()
        val type = match.groupValues[4]
        val code = match.groupValues[5]
        val value = match.groupValues[6]
        when {
            type == "EV_ABS" && code == "ABS_MT_SLOT" -> slot = hex(value)?.takeIf { it in 0..31 }?.toInt() ?: return fail()
            type == "EV_ABS" && code == "ABS_MT_TRACKING_ID" -> {
                val tracking = hex(value) ?: return fail()
                if (tracking == 0xffffffffL) {
                    if (!active.remove(slot) || currentSlot != slot) return fail()
                    releasedX = slotX[slot]; releasedY = slotY[slot]
                } else {
                    if (currentSlot != null || !active.add(slot)) return fail()
                    currentSlot = slot
                    startedMs = time
                    releasedX = null; releasedY = null
                    if (preparing) {
                        preparationX = null; preparationY = null
                        preparationXSeen = slotX[slot] != null
                        preparationYSeen = slotY[slot] != null
                        preparationXChanged = false; preparationYChanged = false
                    }
                }
            }
            type == "EV_ABS" && code == "ABS_MT_POSITION_X" -> {
                val x = hex(value)?.toInt()?.takeIf { it in device.xAxis } ?: return fail()
                if (preparing && slot in active) preparationXSeen = true
                slotX[slot] = x
            }
            type == "EV_ABS" && code == "ABS_MT_POSITION_Y" -> {
                val y = hex(value)?.toInt()?.takeIf { it in device.yAxis } ?: return fail()
                if (preparing && slot in active) preparationYSeen = true
                slotY[slot] = y
            }
            type == "EV_SYN" && code == "SYN_DROPPED" -> return fail()
            type == "EV_SYN" && code == "SYN_REPORT" && currentSlot != null -> {
                val current = currentSlot!!
                if (preparing) {
                    val observedX = (if (active.isEmpty()) releasedX else slotX[current]).takeIf { preparationXSeen }
                    val observedY = (if (active.isEmpty()) releasedY else slotY[current]).takeIf { preparationYSeen }
                    observedX?.let { x ->
                        if (preparationX != null && preparationX != x) preparationXChanged = true
                        preparationX = x
                    }
                    observedY?.let { y ->
                        if (preparationY != null && preparationY != y) preparationYChanged = true
                        preparationY = y
                    }
                    if (active.isEmpty()) {
                        currentSlot = null; startedMs = null
                        if (preparationXChanged && preparationYChanged && slotX[current] != null && slotY[current] != null) {
                            preparing = false
                            return Event.Prepared
                        }
                    }
                    return null
                }
                val x = (if (active.isEmpty()) releasedX else slotX[current]) ?: return fail()
                val y = (if (active.isEmpty()) releasedY else slotY[current]) ?: return fail()
                val point = map(x, y) ?: return fail()
                if (active.isEmpty()) {
                    if (!deliveredDown) return fail()
                    val event = Event.Up(point.first, point.second, time)
                    currentSlot = null; startedMs = null; lastPoint = null; deliveredDown = false
                    return event
                }
                if (!deliveredDown) {
                    deliveredDown = true; lastPoint = point
                    // Code security: a window change after contact start must not be hidden by a later sync frame.
                    return Event.Down(point.first, point.second, startedMs ?: return fail())
                }
                if (point != lastPoint) {
                    lastPoint = point
                    return Event.Move(point.first, point.second, time)
                }
            }
        }
        return null
    }

    private fun map(x: Int, y: Int): Pair<Int, Int>? {
        if (coordinateMapper != null) return coordinateMapper.map(x, y)?.let { it.x to it.y }
        val nx = ((x.toDouble() - device.xAxis.first) / (device.xAxis.last.toDouble() - device.xAxis.first) * (naturalWidth - 1)).roundToInt()
        val ny = ((y.toDouble() - device.yAxis.first) / (device.yAxis.last.toDouble() - device.yAxis.first) * (naturalHeight - 1)).roundToInt()
        return when (rotation) {
            0 -> nx to ny
            1 -> ny to naturalWidth - 1 - nx
            2 -> naturalWidth - 1 - nx to naturalHeight - 1 - ny
            else -> naturalHeight - 1 - ny to nx
        }
    }

    private fun fail(): Event { finished = true; return Event.Failure }
    private fun hex(value: String): Long? = value.toLongOrNull(16)?.takeIf { it in 0..0xffffffffL }

    private companion object {
        val EVENT = Regex("""\[\s*(\d+)\.(\d{1,6})]\s+(?:(/dev/input/event\d+):\s+)?(EV_\w+)\s+(\w+)\s+(\w+)""")
    }
}
