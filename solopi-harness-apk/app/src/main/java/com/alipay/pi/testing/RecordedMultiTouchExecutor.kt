package com.alipay.pi.testing

/** Runs a validated plan against a caller-owned input session and always requests release. */
internal object RecordedMultiTouchExecutor {
    fun run(
        samples: List<RecordedMultiTouchCollector.Sample>, width: Int, height: Int,
        now: () -> Long, awaitUntil: (Long) -> Boolean, healthy: () -> Boolean,
        send: (RecordedMultiTouchCollector.Sample) -> Boolean, release: () -> Boolean
    ): Boolean {
        // Code security: validate the complete untrusted plan before any input is submitted.
        if (!RecordedMultiTouchSchedule.valid(samples, width, height)) return false
        var completed = false
        var released = false
        try {
            if (!healthy()) return false
            val start = now()
            val duration = samples.last().offsetMs
            val slack = maxOf(25L, duration / 4)
            if (start < 0 || start > Long.MAX_VALUE - duration - slack) return false
            for (sample in samples) {
                val deadline = start + sample.offsetMs
                if (!awaitUntil(deadline) || !healthy()) return false
                val before = now()
                if (before < deadline || before > deadline + slack || !send(sample)) return false
                val after = now()
                if (after < before || after > deadline + slack) return false
            }
            completed = true
        } finally {
            released = runCatching(release).getOrDefault(false)
        }
        return completed && released
    }
}
