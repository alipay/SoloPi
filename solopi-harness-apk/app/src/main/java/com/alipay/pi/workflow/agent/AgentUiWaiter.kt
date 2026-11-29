package com.alipay.pi.workflow.agent

import com.alipay.pi.service.accessibility.AccessibilityUiEventClock.Snapshot
import kotlinx.coroutines.delay

internal data class AgentUiSample<T>(val value: T?, val signature: String?, val before: Snapshot, val after: Snapshot)
internal data class AgentUiWaitResult<T>(
    val value: T?, val elapsedMs: Long, val samples: Int, val settled: Boolean, val timedOut: Boolean, val cancelled: Boolean
)

/** Event hints plus repeated fresh-tree signatures; this never grants permission to act. */
internal class AgentUiWaiter<T>(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: suspend (Long) -> Unit = { delay(it) }
) {
    suspend fun await(timeoutMs: Long, baseline: String?, active: () -> Boolean,
                      read: () -> AgentUiSample<T>?): AgentUiWaitResult<T> {
        val started = now(); val deadline = started + timeoutMs
        var stableSince = started
        var previous: AgentUiSample<T>? = null
        var samples = 0
        while (true) {
            if (!active()) return AgentUiWaitResult(null, now() - started, samples, false, false, true)
            val current = read(); samples++
            if (!active()) return AgentUiWaitResult(null, now() - started, samples, false, false, true)
            val time = now()
            val valid = current?.value != null && current.signature != null && current.before.available && current.after.available &&
                current.before.sequence == current.after.sequence
            val same = valid && previous != null && current!!.signature == previous.signature && current.after.sequence == previous.after.sequence
            if (!same) stableSince = time
            val stable = same && time - stableSince >= QUIET_MS && time - current!!.after.lastEventMs >= QUIET_MS
            val changed = valid && (baseline == null || baseline != current!!.signature)
            if (stable && changed) return AgentUiWaitResult(current!!.value, time - started, samples, true, false, false)
            if (time >= deadline) return AgentUiWaitResult(if (stable) current?.value else null, time - started, samples, false, true, false)
            previous = if (valid) current else null
            sleep(minOf(POLL_MS, (deadline - time).coerceAtLeast(0)))
        }
    }

    suspend fun awaitWithGrace(timeoutMs: Long, graceMs: Long, baseline: String, active: () -> Boolean,
                               read: () -> AgentUiSample<T>?): AgentUiWaitResult<T> {
        val first = await(timeoutMs, baseline, active, read)
        if (first.value != null || first.cancelled || graceMs <= 0) return first
        val second = await(graceMs, baseline, active, read)
        return second.copy(elapsedMs = first.elapsedMs + second.elapsedMs, samples = first.samples + second.samples)
    }

    companion object { private const val QUIET_MS = 150L; private const val POLL_MS = 100L }
}
