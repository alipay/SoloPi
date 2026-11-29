package com.alipay.pi.testing

import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint

/** Incrementally validates an entire bounded plan before exposing any sample for execution. */
internal class LocalGesturePlanReceiver(private val width: Int, private val height: Int) {
    private var expectedCount = 0
    private var duration = 0L
    private var terminal = false
    private val samples = ArrayList<LocalGestureSchedule.Sample>()

    internal sealed interface Result {
        data object More : Result
        data object Rejected : Result
        data class Complete(val samples: List<LocalGestureSchedule.Sample>) : Result
    }

    internal fun accept(line: String): Result {
        fun reject(): Result { terminal = true; samples.clear(); return Result.Rejected }
        // Code security: enforce independent bounds before allocating or accepting input.
        if (terminal || width !in 2..16_384 || height !in 2..16_384 || line.length > LiveInputSession.MAX_LINE) return reject()
        val parts = line.split(' ')
        if (parts.any { it.isEmpty() }) return reject()
        fun number(value: String): Long? = value.takeIf { it.isNotEmpty() && it.length <= 5 && it.all(Char::isDigit) }?.toLongOrNull()
        if (expectedCount == 0) {
            if (parts.size != 3 || parts[0] != "PLAN") return reject()
            val count = number(parts[1]) ?: return reject()
            val durationMs = number(parts[2]) ?: return reject()
            if (count !in 2..4_096 || durationMs !in 1..30_000) return reject()
            expectedCount = count.toInt(); duration = durationMs
            return Result.More
        }
        if (samples.size == expectedCount) {
            if (line != "END" || samples.first().offsetMs != 0L || samples.last().offsetMs != duration) return reject()
            terminal = true
            return Result.Complete(samples.toList())
        }
        if (parts.size != 4 || parts[0] != "P") return reject()
        val time = number(parts[1]) ?: return reject()
        val x = number(parts[2]) ?: return reject()
        val y = number(parts[3]) ?: return reject()
        if (time > duration || x >= width || y >= height || samples.lastOrNull()?.let { time <= it.offsetMs } == true) return reject()
        samples.add(LocalGestureSchedule.Sample(time, ScreenPoint(x.toInt(), y.toInt())))
        return Result.More
    }
}
