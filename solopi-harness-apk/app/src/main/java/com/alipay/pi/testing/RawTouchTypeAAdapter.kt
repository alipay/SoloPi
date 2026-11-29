package com.alipay.pi.testing

/** Converts complete, identified single-contact type-A frames into the existing slot event stream. */
internal class RawTouchTypeAAdapter(private val device: RawTouchDeviceDiscovery.Device) {
    private data class Contact(val id: Long, val x: Int, val y: Int)
    private var button: Boolean? = null
    private var downTimestamp: String? = null
    private var activeId: Long? = null
    private var packetId: Long? = null
    private var packetX: Int? = null
    private var packetY: Int? = null
    private var contact: Contact? = null
    private var lastTime: Long? = null

    fun accept(line: String): List<String> {
        require(line.length <= 512) { "Input event exceeded its limit" }
        val match = EVENT.matchEntire(line.trim()) ?: run {
            require(!line.trimStart().startsWith("[")) { "Malformed input event" }
            return emptyList()
        }
        if (match.groupValues[3].isNotEmpty() && match.groupValues[3] != device.path) return emptyList()
        val seconds = match.groupValues[1].toLongOrNull() ?: error("Invalid input time")
        val fraction = match.groupValues[2].padEnd(6, '0').take(6).toLongOrNull() ?: error("Invalid input time")
        require(seconds <= Long.MAX_VALUE / 1000 - 1) { "Invalid input time" }
        val time = seconds * 1000 + fraction / 1000
        require(lastTime == null || time >= lastTime!!) { "Input time moved backwards" }
        lastTime = time
        val timestamp = "[ ${match.groupValues[1]}.${match.groupValues[2]}]"
        val type = match.groupValues[4]; val code = match.groupValues[5]; val value = match.groupValues[6]
        require(type != "EV_ABS" || code != "ABS_MT_SLOT") { "Input protocol changed" }
        if (type == "EV_KEY" && code in MULTI_TOUCH_BUTTONS) {
            require(value == "UP" || value == "00000000" || value == "0") { "Multiple contacts are unsupported" }
        }
        // Code security: a stream may attach halfway through an existing contact; ignore it until a button transition.
        if (button == null && activeId == null && (type == "EV_ABS" || (type == "EV_SYN" && code == "SYN_MT_REPORT"))) return emptyList()
        when {
            type == "EV_KEY" && code == "BTN_TOUCH" -> {
                val pressed = when (value) {
                    "DOWN", "00000001", "1" -> true
                    "UP", "00000000", "0" -> false
                    else -> error("Invalid touch button")
                }
                if (pressed) {
                    require(button != true && activeId == null) { "Unexpected touch button down" }
                    downTimestamp = timestamp
                } else if (activeId != null) {
                    require(button == true) { "Unexpected touch button up" }
                } else {
                    require(downTimestamp == null) { "Touch released before its first complete frame" }
                }
                button = pressed
            }
            type == "EV_ABS" && code == "ABS_MT_TRACKING_ID" -> {
                require(packetId == null) { "Duplicate tracking identifier" }
                packetId = hex(value) ?: error("Invalid tracking identifier")
            }
            type == "EV_ABS" && code == "ABS_MT_POSITION_X" -> {
                require(packetX == null) { "Duplicate touch axis" }
                packetX = hex(value)?.toInt()?.takeIf { it in device.xAxis } ?: error("Invalid touch axis")
            }
            type == "EV_ABS" && code == "ABS_MT_POSITION_Y" -> {
                require(packetY == null) { "Duplicate touch axis" }
                packetY = hex(value)?.toInt()?.takeIf { it in device.yAxis } ?: error("Invalid touch axis")
            }
            type == "EV_SYN" && code == "SYN_DROPPED" -> error("Input synchronization lost")
            type == "EV_SYN" && code == "SYN_MT_REPORT" -> finishPacket()
            type == "EV_SYN" && code == "SYN_REPORT" -> {
                finishPacket()
                val frame = contact
                contact = null
                if (button == null) return emptyList() // A contact already held at stream startup is not reconstructed.
                if (button == true) {
                    require(frame != null) { "Incomplete touch frame" }
                    val starting = activeId == null
                    if (starting) {
                        require(downTimestamp != null) { "Touch began before observation" }
                        activeId = frame.id
                    } else require(activeId == frame.id) { "Touch contact changed" }
                    val events = mutableListOf<String>()
                    if (starting) events += event(downTimestamp!!, "EV_ABS", "ABS_MT_TRACKING_ID", hex(frame.id))
                    events += event(timestamp, "EV_ABS", "ABS_MT_POSITION_X", hex(frame.x.toLong() and 0xffffffffL))
                    events += event(timestamp, "EV_ABS", "ABS_MT_POSITION_Y", hex(frame.y.toLong() and 0xffffffffL))
                    events += event(timestamp, "EV_SYN", "SYN_REPORT", "00000000")
                    downTimestamp = null
                    return events
                }
                require(frame == null) { "Touch remained after release" }
                if (activeId != null) {
                    activeId = null; downTimestamp = null
                    return listOf(event(timestamp, "EV_ABS", "ABS_MT_TRACKING_ID", "ffffffff"),
                        event(timestamp, "EV_SYN", "SYN_REPORT", "00000000"))
                }
                downTimestamp = null
            }
        }
        return emptyList()
    }

    private fun finishPacket() {
        val id = packetId; val x = packetX; val y = packetY
        packetId = null; packetX = null; packetY = null
        if (id == null && x == null && y == null) return
        if (id == 0xffffffffL && x == null && y == null) return
        // Code security: never forward a partial packet or choose one contact from a multi-touch frame.
        require(id != null && id != 0xffffffffL && x != null && y != null) { "Incomplete touch contact" }
        require(contact == null) { "Multiple contacts are unsupported" }
        contact = Contact(id, x, y)
    }

    private fun event(timestamp: String, type: String, code: String, value: String) = "$timestamp $type $code $value"
    private fun hex(value: Long) = value.toString(16).padStart(8, '0')
    private fun hex(value: String): Long? = value.toLongOrNull(16)?.takeIf { it in 0..0xffffffffL }

    companion object {
        private val MULTI_TOUCH_BUTTONS = setOf("BTN_TOOL_DOUBLETAP", "BTN_TOOL_TRIPLETAP", "BTN_TOOL_QUADTAP", "BTN_TOOL_QUINTTAP")
        private val EVENT = Regex("""\[\s*(\d+)\.(\d{1,6})]\s+(?:(/dev/input/event\d+):\s+)?(EV_\w+)\s+(\w+)\s+(\w+)""")
    }
}
