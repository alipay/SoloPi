package com.alipay.pi.testing

/** Process-local reservation held until the service has actually released its resources. */
internal class StressSessionGate {
    data class Lease(val generation: Long, val sessionId: String?, val adjustable: Boolean = false)
    private var nextGeneration = 0L
    private var current: Lease? = null
    private var stopping = false

    @Synchronized fun reserve(sessionId: String? = null, adjustable: Boolean = false): Lease? {
        if (current != null) return null
        check(nextGeneration < Long.MAX_VALUE)
        return Lease(++nextGeneration, sessionId, adjustable).also { current = it; stopping = false }
    }

    @Synchronized fun current(): Lease? = current
    @Synchronized fun canStart(generation: Long): Boolean = current?.generation == generation && !stopping

    /** A null session ID means an explicit local user/tool stop of the current session. */
    @Synchronized fun requestStop(sessionId: String? = null, generation: Long? = null): Lease? {
        val lease = current ?: return null
        if (sessionId != null && lease.sessionId != sessionId) return null
        if (generation != null && lease.generation != generation) return null
        if (stopping) return null
        stopping = true
        return lease
    }

    @Synchronized fun isStopping(generation: Long): Boolean = current?.generation == generation && stopping
    @Synchronized fun undoStop(generation: Long) {
        if (current?.generation == generation) stopping = false
    }
    @Synchronized fun release(generation: Long) {
        if (current?.generation == generation) { current = null; stopping = false }
    }
}
