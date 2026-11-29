package com.alipay.pi.testing

/** Per-metric admission and adaptive interval for the legacy recording scheduler. */
internal class LegacyMetricSchedule(minimumIntervalsMs: Map<String, Long>) {
    private data class State(
        val minimumMs: Long,
        var intervalMs: Long = minimumMs,
        var lastStartedMs: Long? = null,
        var running: Boolean = false,
        var shortCalls: Int = 0
    )

    private val states = minimumIntervalsMs.mapValues { (_, interval) ->
        require(interval > 0)
        State(interval)
    }
    private var stopped = false

    @Synchronized
    fun tryStart(metric: String, nowMs: Long): Boolean {
        val state = states[metric] ?: return false
        if (stopped || state.running) return false
        val last = state.lastStartedMs
        if (last != null && (nowMs < last || nowMs - last < state.intervalMs)) return false
        state.running = true
        state.lastStartedMs = nowMs
        return true
    }

    @Synchronized
    fun finish(metric: String, durationMs: Long) {
        val state = states[metric] ?: return
        if (!state.running) return
        state.running = false
        val duration = durationMs.coerceAtLeast(0)
        if (duration > state.intervalMs) {
            state.intervalMs = duration
            state.shortCalls = 0
        } else if (duration < state.intervalMs / 2) {
            state.shortCalls++
            if (state.shortCalls >= 2) state.intervalMs = state.minimumMs
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
    }

    companion object {
        const val TICK_MS = 500L

        fun intervals(sdkInt: Int): Map<String, Long> = mapOf(
            "CPU" to 20L,
            "Memory" to if (sdkInt >= 29) 1_000L else 10L,
            "Status" to 20L,
            "FPS" to 800L,
            "Network" to 400L,
            "Battery" to 250L,
            "Temperature" to 500L,
            "Response" to 250L
        )
    }
}
