package com.alipay.pi.testing

/** Receives an entire bounded plan before exposing it to the input executor. */
internal class LocalMultiTouchPlanReceiver(private val width: Int, private val height: Int) {
    sealed interface Result {
        data object More : Result
        data object Rejected : Result
        data class Complete(val samples: List<RecordedMultiTouchCollector.Sample>) : Result
    }

    private var count = 0
    private var terminal = false
    private val samples = mutableListOf<RecordedMultiTouchCollector.Sample>()

    fun accept(line: String): Result {
        fun reject(): Result { terminal = true; samples.clear(); return Result.Rejected }
        // Code security: bound untrusted helper input before parsing or allocating.
        if (terminal || line.length > LiveInputSession.MAX_LINE || width !in 2..16_384 || height !in 2..16_384) return reject()
        val parts = line.split(' ')
        if (parts.any { it.isEmpty() }) return reject()
        fun number(value: String): Int? = value.takeIf { it.length in 1..5 && it.all(Char::isDigit) }?.toIntOrNull()
        if (count == 0) {
            if (parts.size != 2 || parts[0] != "MULTI") return reject()
            count = number(parts[1])?.takeIf { it in 4..4096 } ?: return reject()
            return Result.More
        }
        if (samples.size == count) {
            if (line != "END" || !RecordedMultiTouchSchedule.valid(samples, width, height)) return reject()
            terminal = true
            return Result.Complete(samples.toList())
        }
        if (parts.size < 8 || parts[0] != "M") return reject()
        val time = number(parts[1]) ?: return reject()
        val action = runCatching { LiveMultiPointerTracker.Action.valueOf(parts[2]) }.getOrNull() ?: return reject()
        val index = number(parts[3]) ?: return reject()
        val size = number(parts[4])?.takeIf { it in 1..2 } ?: return reject()
        if (parts.size != 5 + size * 3) return reject()
        val pointers = (0 until size).map { n ->
            val base = 5 + n * 3
            RecordedMultiTouchCollector.Pointer(number(parts[base]) ?: return reject(),
                number(parts[base + 1]) ?: return reject(), number(parts[base + 2]) ?: return reject())
        }
        samples += RecordedMultiTouchCollector.Sample(action, index, time.toLong(), pointers)
        return Result.More
    }
}
