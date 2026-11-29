package com.alipay.pi.testing

/** Selects at most one verified touch release without retaining positions or event contents. */
internal class ManualResponseMarker(private val firstFrameElapsedMs: Long) {
    private var finished = false

    @Synchronized
    fun accept(
        gestureStartUptimeMs: Long,
        gestureDurationMs: Long,
        nowUptimeMs: Long,
        nowElapsedMs: Long,
        windowVerified: Boolean
    ): Long? {
        if (finished || !windowVerified || gestureStartUptimeMs <= 0 || gestureDurationMs < 0 ||
            nowUptimeMs < 0 || nowElapsedMs < nowUptimeMs || gestureStartUptimeMs > Long.MAX_VALUE - gestureDurationMs) return null
        val releaseUptime = gestureStartUptimeMs + gestureDurationMs
        // Reject stale or future input: clock conversion is only valid near the observed event.
        if (releaseUptime > nowUptimeMs || nowUptimeMs - releaseUptime > 1_000L) return null
        val delta = nowUptimeMs - releaseUptime
        if (delta > nowElapsedMs) return null
        val releaseElapsed = nowElapsedMs - delta
        if (releaseElapsed < firstFrameElapsedMs || firstFrameElapsedMs < 0) return null
        finished = true
        return releaseElapsed
    }

    @Synchronized fun close() { finished = true }
}
