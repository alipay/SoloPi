package com.alipay.pi.testing

/** Version 2 is explicitly selected by the caller; it is never accepted by the version 1 parser. */
internal object LiveMultiProtocol {
    const val MAX_LINE = 80
    sealed interface Command {
        val sequence: Long
        data class Check(override val sequence: Long, val digest: String) : Command
        data class Ping(override val sequence: Long) : Command
        data class Stop(override val sequence: Long) : Command
        data class Motion(override val sequence: Long, val action: LiveMultiPointerTracker.Action,
                          val actionIndex: Int, val pointers: List<LiveMultiPointerTracker.Pointer>) : Command
    }

    fun parse(line: String): Command? {
        if (line.length > MAX_LINE || line.any { it.code !in 32..126 }) return null
        val fields = line.split(' ')
        if (fields.size < 2 || fields.any { it.isEmpty() }) return null
        val sequence = fields[1].toLongOrNull()?.takeIf { it in 1..100_000 } ?: return null
        return when (fields[0]) {
            "PING" -> if (fields.size == 2) Command.Ping(sequence) else null
            "STOP" -> if (fields.size == 2) Command.Stop(sequence) else null
            "CHECK" -> if (fields.size == 3 && fields[2].matches(Regex("^[0-9a-f]{64}$"))) Command.Check(sequence, fields[2]) else null
            "M" -> {
                if (fields.size < 5) return null
                val action = when (fields[2]) {
                    "D" -> LiveMultiPointerTracker.Action.DOWN
                    "PD" -> LiveMultiPointerTracker.Action.POINTER_DOWN
                    "M" -> LiveMultiPointerTracker.Action.MOVE
                    "PU" -> LiveMultiPointerTracker.Action.POINTER_UP
                    "U" -> LiveMultiPointerTracker.Action.UP
                    else -> return null
                }
                val index = fields[3].toIntOrNull() ?: return null
                val count = fields[4].toIntOrNull()?.takeIf { it in 1..2 } ?: return null
                if (fields.size != 5 + count * 5 || index !in 0 until count) return null
                val pointers = (0 until count).map { i ->
                    val at = 5 + i * 5
                    val id = fields[at].toIntOrNull() ?: return null
                    val slot = fields[at + 1].toIntOrNull() ?: return null
                    val tracking = fields[at + 2].toLongOrNull() ?: return null
                    val x = fields[at + 3].toIntOrNull() ?: return null
                    val y = fields[at + 4].toIntOrNull() ?: return null
                    if (id !in 0..1 || slot !in 0..31 || tracking !in 0..0xfffffffeL || x !in 0..16_383 || y !in 0..16_383) return null
                    LiveMultiPointerTracker.Pointer(id, slot, tracking, x, y)
                }
                Command.Motion(sequence, action, index, pointers)
            }
            else -> null
        }
    }

    fun format(sequence: Long, action: LiveMultiPointerTracker.Action, index: Int,
               pointers: List<LiveMultiPointerTracker.Pointer>): String {
        val code = when (action) {
            LiveMultiPointerTracker.Action.DOWN -> "D"
            LiveMultiPointerTracker.Action.POINTER_DOWN -> "PD"
            LiveMultiPointerTracker.Action.MOVE -> "M"
            LiveMultiPointerTracker.Action.POINTER_UP -> "PU"
            LiveMultiPointerTracker.Action.UP -> "U"
            LiveMultiPointerTracker.Action.CANCEL -> error("Cancellation is controlled by the peer")
        }
        val line = "M $sequence $code $index ${pointers.size} " + pointers.joinToString(" ") { "${it.id} ${it.slot} ${it.trackingId} ${it.x} ${it.y}" }
        require(parse(line) is Command.Motion) { "Invalid or oversized multi-touch event" }
        return line
    }

    fun parseReady(line: String): LiveInputSession.Display? {
        val fields = line.split(' ')
        if (fields.size != 6 || fields[0] != "READY" || fields[1] != "2" || fields[2] != "2") return null
        val width = fields[3].toIntOrNull()?.takeIf { it in 2..16_384 } ?: return null
        val height = fields[4].toIntOrNull()?.takeIf { it in 2..16_384 } ?: return null
        val rotation = fields[5].toIntOrNull()?.takeIf { it in 0..3 } ?: return null
        return LiveInputSession.Display(width, height, rotation)
    }
}
