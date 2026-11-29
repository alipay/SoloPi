package com.alipay.pi.service.accessibility

/** Content-free event counter. A stable event sequence is a hint, not permission to act. */
internal object AccessibilityUiEventClock {
    internal data class Snapshot(val sequence: Long, val lastEventMs: Long, val available: Boolean)
    private var owner: Any? = null
    private var sequence = 0L
    private var lastEventMs = 0L

    @Synchronized fun connected(service: Any) { owner = service; changedLocked() }
    @Synchronized fun disconnected(service: Any) { if (owner === service) { owner = null; changedLocked() } }
    @Synchronized fun changed(service: Any) { if (owner === service) changedLocked() }
    @Synchronized fun snapshot() = Snapshot(sequence, lastEventMs, owner != null)

    private fun changedLocked() { sequence++; lastEventMs = System.nanoTime() / 1_000_000L }
}
