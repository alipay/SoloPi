package com.alipay.pi.testing

/** Independent scheduler prototype. The caller owns the input session and its cancellation signal. */
internal object LocalGestureScheduleExecutor {
    internal enum class Action { DOWN, MOVE, UP }

    internal fun run(
        samples: List<LocalGestureSchedule.Sample>,
        now: () -> Long,
        awaitUntil: (Long) -> Boolean,
        healthy: () -> Boolean,
        send: (Action, LocalGestureSchedule.Sample) -> Boolean,
        close: () -> Unit
    ): Boolean {
        // Code security: validate the entire schedule before attempting DOWN.
        if (samples.size !in 2..4_096 || samples.first().offsetMs != 0L ||
            samples.last().offsetMs !in 1L..30_000L ||
            samples.zipWithNext().any { (a, b) -> a.offsetMs >= b.offsetMs } ||
            samples.any { it.point.x < 0 || it.point.y < 0 }) return false
        try {
            if (!healthy()) return false
            val started = now()
            val duration = samples.last().offsetMs
            val slack = maxOf(25L, duration / 4)
            if (started < 0 || started > Long.MAX_VALUE - duration - slack) return false
            fun onTime(offset: Long): Boolean {
                val current = now()
                return current >= started + offset && current <= started + offset + slack
            }
            if (!send(Action.DOWN, samples.first())) return false
            if (!onTime(0)) return false
            for (sample in samples.drop(1)) {
                if (!awaitUntil(started + sample.offsetMs) || !healthy() || !onTime(sample.offsetMs) ||
                    !send(Action.MOVE, sample) || !onTime(sample.offsetMs)) return false
            }
            if (!healthy()) return false
            return send(Action.UP, samples.last()) && onTime(duration)
        } finally {
            close()
        }
    }
}
