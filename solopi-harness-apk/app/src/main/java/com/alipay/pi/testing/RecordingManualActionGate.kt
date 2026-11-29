package com.alipay.pi.testing

internal enum class ManualDispatchResult { SUCCESS, REJECTED, UNCERTAIN }

/** Tracks manual-operation intervals in uptime, including events delivered after the UI closes. */
internal class RecordingManualActionGate {
    private data class Interval(val start: Long, val end: Long)
    private var recordingId: String? = null
    private var startedAt: Long? = null
    private val completed = ArrayDeque<Interval>()

    @Synchronized fun reset(id: String?) {
        recordingId = id
        startedAt = null
        completed.clear()
    }

    @Synchronized fun begin(id: String, uptimeMs: Long): Boolean {
        if (id != recordingId || startedAt != null || uptimeMs < 0) return false
        startedAt = uptimeMs
        return true
    }

    @Synchronized fun isActive(id: String): Boolean = id == recordingId && startedAt != null

    @Synchronized fun end(id: String, uptimeMs: Long): Boolean {
        val start = startedAt ?: return false
        if (id != recordingId || uptimeMs < start) return false
        completed.addLast(Interval(start, uptimeMs))
        // Fail closed after excessive manual operations instead of forgetting a still-queued interval.
        if (completed.size > 128) return false
        startedAt = null
        return true
    }

    @Synchronized fun overlaps(id: String?, fromMs: Long, toMs: Long): Boolean {
        if (id == null || id != recordingId || fromMs < 0 || toMs < fromMs) return true
        if (startedAt?.let { toMs >= it } == true) return true
        return completed.any { fromMs <= it.end && toMs >= it.start }
    }
}
