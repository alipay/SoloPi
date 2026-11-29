package com.alipay.pi.testing

/** Bounded device-clock schedule for separate taps; no event is sent after cancellation. */
internal object LocalMultiTapSchedule {
    data class Plan(val count: Int, val intervalMs: Long, val x: Int, val y: Int) {
        val holdMs: Long get() = minOf(40L, intervalMs / 2)
        val durationMs: Long get() = (count - 1L) * intervalMs + holdMs
    }

    fun parse(line: String, width: Int, height: Int): Plan? {
        val parts = line.split(' ')
        if (parts.size != 5 || parts[0] != "TAPS" || line.length > LiveInputSession.MAX_LINE) return null
        val numbers = parts.drop(1).map { it.takeIf { s -> s.isNotEmpty() && s.length <= 5 && s.all(Char::isDigit) }?.toIntOrNull() }
        if (numbers.any { it == null }) return null
        val (count, interval, x, y) = numbers.map { it!! }
        if (count !in 1..99 || interval !in 20..2000 || width !in 2..16_384 || height !in 2..16_384 || x !in 0 until width || y !in 0 until height) return null
        return Plan(count, interval.toLong(), x, y).takeIf { it.durationMs <= 30_000L }
    }

    fun run(plan: Plan, now: () -> Long, awaitUntil: (Long) -> Boolean, healthy: () -> Boolean,
            check: () -> Boolean, send: (Boolean) -> Long?, close: () -> Unit): Boolean {
        try {
            if (!healthy() || !check()) return false
            val start = send(true) ?: return false
            if (start < 0 || start > Long.MAX_VALUE - plan.durationMs - 25L) return false
            repeat(plan.count) { index ->
                val down = start + index * plan.intervalMs
                val up = down + plan.holdMs
                if (index > 0) {
                    if (!awaitUntil(down) || !healthy() || now() !in down..(down + 25L) || !check() || now() !in down..(down + 25L)) return false
                    val dispatched = send(true) ?: return false
                    if (dispatched !in down..(down + 25L)) return false
                }
                if (!awaitUntil(up) || !healthy() || now() !in up..(up + 25L)) return false
                val dispatched = send(false) ?: return false
                if (dispatched !in up..(up + 25L) || now() > up + 25L) return false
            }
            return true
        } finally { close() }
    }
}
