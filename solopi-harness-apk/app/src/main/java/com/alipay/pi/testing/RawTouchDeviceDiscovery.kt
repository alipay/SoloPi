package com.alipay.pi.testing

/** Parses getevent -lp output; it never selects a guessed or ambiguous input device. */
internal object RawTouchDeviceDiscovery {
    enum class Protocol { TYPE_A, TYPE_B }
    data class Device(val path: String, val xAxis: IntRange, val yAxis: IntRange, val protocol: Protocol = Protocol.TYPE_B)
    sealed interface Result {
        data class Found(val device: Device) : Result
        data object Unavailable : Result
        data object Ambiguous : Result
    }

    private const val MAX_OUTPUT = 256 * 1024
    private val header = Regex("^add device \\d+: (/dev/input/event\\d+)\\s*$")
    private val axis = Regex("^\\s*(?:ABS \\([0-9a-fA-F]{4}\\):\\s*)?(ABS_MT_POSITION_[XY])\\s*:\\s*value\\s+-?\\d+,\\s*min\\s+(-?\\d+),\\s*max\\s+(-?\\d+)(?:,|\\s|$).*$")

    fun parse(output: String): Result {
        if (output.length > MAX_OUTPUT) return Result.Unavailable
        val candidates = mutableListOf<Device>()
        var path: String? = null
        var x: IntRange? = null
        var y: IntRange? = null
        var direct = false
        var slot = false
        var tracking = false
        var touchButton = false
        var malformed = false
        var directCount = 0
        fun finish() {
            val validPath = path
            val validX = x
            val validY = y
            if (direct) directCount++
            if (!malformed && direct && tracking && (slot || touchButton) && validPath != null && validX != null && validY != null) {
                candidates.add(Device(validPath, validX, validY, if (slot) Protocol.TYPE_B else Protocol.TYPE_A))
            }
        }
        for (line in output.lineSequence()) {
            val match = header.matchEntire(line.trim())
            if (match != null) {
                finish()
                path = match.groupValues[1]
                x = null; y = null; direct = false; slot = false; tracking = false; touchButton = false; malformed = false
                continue
            }
            if (path == null) continue
            val tokens = line.trim().split(Regex("\\s+"))
            if ("INPUT_PROP_DIRECT" in tokens) direct = true
            if (tokens.any { it.trimEnd(':') == "ABS_MT_SLOT" }) slot = true
            if (tokens.any { it.trimEnd(':') == "ABS_MT_TRACKING_ID" }) tracking = true
            if (tokens.any { it.trimEnd(':') == "BTN_TOUCH" }) touchButton = true
            val entry = axis.matchEntire(line)
            if (entry != null) {
                val min = entry.groupValues[2].toIntOrNull()
                val max = entry.groupValues[3].toIntOrNull()
                if (min == null || max == null || min >= max) { malformed = true; continue }
                if (entry.groupValues[1] == "ABS_MT_POSITION_X") {
                    if (x != null) malformed = true
                    x = min..max
                } else {
                    if (y != null) malformed = true
                    y = min..max
                }
            } else if (line.contains("ABS_MT_POSITION_X") || line.contains("ABS_MT_POSITION_Y")) {
                malformed = true
            }
        }
        finish()
        if (directCount > 1) return Result.Ambiguous
        return if (directCount == 1 && candidates.size == 1) Result.Found(candidates.single()) else Result.Unavailable
    }
}
