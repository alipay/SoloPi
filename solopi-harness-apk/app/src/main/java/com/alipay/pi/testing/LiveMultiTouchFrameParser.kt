package com.alipay.pi.testing

import kotlin.math.roundToInt

/** Parses protocol-B frames without emitting partial contacts or guessing missing coordinates. */
internal class LiveMultiTouchFrameParser(
    private val device: RawTouchDeviceDiscovery.Device,
    private val naturalWidth: Int,
    private val naturalHeight: Int,
    private val rotation: Int,
    private val coordinateMapper: RawTouchCoordinateMapper? = null,
    allowIncompletePreparation: Boolean = false
) {
    data class Frame(
        val contacts: List<LiveMultiPointerTracker.Contact>,
        val released: List<LiveMultiPointerTracker.Contact>,
        val timeMs: Long,
        val earliestDownMs: Long?
    )
    sealed interface Result {
        data class Complete(val frame: Frame) : Result
        data object IncompletePreparation : Result
        data object Failure : Result
    }
    private data class ContactState(val trackingId: Long, val downMs: Long)
    private data class Released(val slot: Int, val trackingId: Long, val x: Int?, val y: Int?)

    private var slot = 0
    private val active = mutableMapOf<Int, ContactState>()
    private val xs = mutableMapOf<Int, Int>()
    private val ys = mutableMapOf<Int, Int>()
    private val released = mutableListOf<Released>()
    private val addedThisFrame = mutableSetOf<Int>()
    private var lastTime: Long? = null
    private var gestureStarted: Long? = null
    private var frameEarliestDown: Long? = null
    private var failed = false
    private var preparing = allowIncompletePreparation

    fun finishPreparation() {
        check(preparing && active.isEmpty() && released.isEmpty())
        preparing = false
    }

    init {
        require(Regex("/dev/input/event[0-9]+").matches(device.path))
        require(device.protocol == RawTouchDeviceDiscovery.Protocol.TYPE_B)
        require(device.xAxis.first < device.xAxis.last && device.yAxis.first < device.yAxis.last)
        require(naturalWidth > 1 && naturalHeight > 1 && rotation in 0..3)
    }

    fun accept(line: String): Result? {
        if (failed) return null
        if (line.length > 512) return fail()
        val match = EVENT.matchEntire(line.trim())
            ?: return if (line.contains("${device.path}:") || line.trimStart().startsWith("[")) fail() else null
        if (match.groupValues[3].isNotEmpty() && match.groupValues[3] != device.path) return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return fail()
        val micros = match.groupValues[2].padEnd(6, '0').take(6).toLongOrNull() ?: return fail()
        if (seconds > Long.MAX_VALUE / 1000 - 1) return fail()
        val now = seconds * 1000 + micros / 1000
        if (lastTime?.let { now < it } == true || gestureStarted?.let { now - it > 30_000 } == true) return fail()
        lastTime = now
        val type = match.groupValues[4]
        val code = match.groupValues[5]
        val raw = match.groupValues[6]
        when {
            type == "EV_ABS" && code == "ABS_MT_SLOT" -> slot = hex(raw)?.takeIf { it <= 31 }?.toInt() ?: return fail()
            type == "EV_ABS" && code == "ABS_MT_TRACKING_ID" -> {
                val id = hex(raw) ?: return fail()
                if (id == 0xffffffffL) {
                    val old = active.remove(slot) ?: return fail()
                    // A complete down/up between sync frames cannot be reconstructed safely.
                    if (slot in addedThisFrame) return fail()
                    released += Released(slot, old.trackingId, xs[slot], ys[slot])
                    if (active.isEmpty()) {
                        frameEarliestDown = listOfNotNull(frameEarliestDown, gestureStarted).minOrNull()
                        gestureStarted = null
                    }
                } else {
                    if (active.containsKey(slot) || active.size >= 2 || active.values.any { it.trackingId == id } ||
                        released.any { it.trackingId == id }) return fail()
                    active[slot] = ContactState(id, now)
                    addedThisFrame += slot
                    if (gestureStarted == null) gestureStarted = now
                    frameEarliestDown = listOfNotNull(frameEarliestDown, now).minOrNull()
                }
            }
            type == "EV_ABS" && code == "ABS_MT_POSITION_X" ->
                xs[slot] = hex(raw)?.toInt()?.takeIf { it in device.xAxis } ?: return fail()
            type == "EV_ABS" && code == "ABS_MT_POSITION_Y" ->
                ys[slot] = hex(raw)?.toInt()?.takeIf { it in device.yAxis } ?: return fail()
            type == "EV_SYN" && code == "SYN_DROPPED" -> return fail()
            type == "EV_SYN" && code == "SYN_REPORT" -> {
                val missingCoordinates = active.keys.any { xs[it] == null || ys[it] == null } || released.any { it.x == null || it.y == null }
                if (missingCoordinates && preparing) {
                    released.clear(); addedThisFrame.clear(); frameEarliestDown = null
                    if (active.isEmpty()) gestureStarted = null
                    return Result.IncompletePreparation
                }
                fun contact(slot: Int, id: Long, x: Int?, y: Int?): LiveMultiPointerTracker.Contact? {
                    val point = if (x != null && y != null) map(x, y) else null
                    return point?.let { LiveMultiPointerTracker.Contact(slot, id, it.first, it.second) }
                }
                val contacts = active.entries.sortedBy { it.key }.map { (s, v) -> contact(s, v.trackingId, xs[s], ys[s]) ?: return fail() }
                val lifted = released.map { contact(it.slot, it.trackingId, it.x, it.y) ?: return fail() }
                val frame = Frame(contacts, lifted, now, listOfNotNull(frameEarliestDown, gestureStarted).minOrNull())
                released.clear(); addedThisFrame.clear(); frameEarliestDown = null
                if (active.isEmpty()) gestureStarted = null
                return Result.Complete(frame)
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

    private fun fail(): Result { failed = true; return Result.Failure }
    private fun hex(value: String): Long? = value.toLongOrNull(16)?.takeIf { it in 0..0xffffffffL }
    private companion object {
        val EVENT = Regex("""\[\s*(\d+)\.(\d{1,6})]\s+(?:(/dev/input/event\d+):\s+)?(EV_\w+)\s+(\w+)\s+(\w+)""")
    }
}
