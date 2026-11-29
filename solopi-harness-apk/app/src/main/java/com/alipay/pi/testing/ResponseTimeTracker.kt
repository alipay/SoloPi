package com.alipay.pi.testing

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import javax.inject.Inject
import javax.inject.Singleton

internal enum class ResponseAccessibilityEventType {
    CLICK,
    CONTENT_CHANGE
}

internal fun sameInstantResponseSource(eventTime: Long, eventSource: Any?, priorTime: Long, priorSource: Any?): Boolean =
    eventTime > 0L && eventTime == priorTime && eventSource != null && eventSource == priorSource

data class ResponseTimeEventDraft(
    val sessionId: String,
    val clickedAtMs: Long,
    val sourceLabel: String?,
    val responseTimeMs: Long,
    val refreshTimeMs: Long,
    val changeEventCount: Int
)

@Singleton
class ResponseTimeTracker internal constructor(
    private val nowMs: () -> Long
) {
    @Inject
    constructor() : this(System::currentTimeMillis)

    private data class ActiveTracking(
        val sessionId: String,
        val targetPackage: String,
        val quietPeriodMs: Long,
        val minEventTimeMs: Long,
        var accepting: Boolean = true,
        var pending: PendingClick? = null,
        var recentContentSource: AccessibilityNodeInfo? = null,
        var recentContentTimeMs: Long = 0L,
        val completed: MutableList<ResponseTimeEventDraft> = mutableListOf()
    )

    private data class PendingClick(
        val eventTimeMs: Long,
        val clickedAtMs: Long,
        val sourceLabel: String?,
        var firstChangeTimeMs: Long? = null,
        var lastChangeTimeMs: Long? = null,
        var changeEventCount: Int = 0
    )

    private val lock = Any()
    private var active: ActiveTracking? = null

    fun start(
        sessionId: String,
        targetPackage: String,
        quietPeriodMs: Long = DEFAULT_QUIET_PERIOD_MS,
        minEventTimeMs: Long = Long.MIN_VALUE
    ) {
        synchronized(lock) {
            active?.recentContentSource?.recycle()
            active = ActiveTracking(
                sessionId = sessionId,
                targetPackage = targetPackage,
                quietPeriodMs = quietPeriodMs.coerceIn(250L, 10_000L),
                minEventTimeMs = minEventTimeMs
            )
        }
    }

    internal fun closeToNewEvents(sessionId: String) = synchronized(lock) {
        active?.takeIf { it.sessionId == sessionId }?.accepting = false
    }

    fun stop(sessionId: String): List<ResponseTimeEventDraft> = synchronized(lock) {
        val tracking = active?.takeIf { it.sessionId == sessionId } ?: return@synchronized emptyList()
        finalizePending(tracking)
        tracking.recentContentSource?.recycle()
        active = null
        tracking.completed.toList()
    }

    internal fun drainCompleted(sessionId: String, nowUptimeMs: Long): List<ResponseTimeEventDraft> = synchronized(lock) {
        val tracking = active?.takeIf { it.sessionId == sessionId } ?: return@synchronized emptyList()
        val lastChange = tracking.pending?.lastChangeTimeMs
        if (lastChange != null && nowUptimeMs >= lastChange && nowUptimeMs - lastChange >= tracking.quietPeriodMs) {
            finalizePending(tracking)
        }
        tracking.completed.toList().also { tracking.completed.clear() }
    }

    internal fun restoreCompleted(sessionId: String, events: List<ResponseTimeEventDraft>) = synchronized(lock) {
        active?.takeIf { it.sessionId == sessionId }?.completed?.addAll(0, events)
    }

    fun onAccessibilityEvent(event: AccessibilityEvent) {
        val type = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> ResponseAccessibilityEventType.CLICK
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> ResponseAccessibilityEventType.CONTENT_CHANGE
            else -> return
        }
        val label = event.text.joinToString(" ").trim().takeIf { it.isNotEmpty() }
            ?: event.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val packageName = event.packageName?.toString().orEmpty()
        val time = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
        synchronized(lock) {
            val tracking = active ?: return
            if (!tracking.accepting || time < tracking.minEventTimeMs || packageName != tracking.targetPackage) return
            val source = event.source
            try {
                val sameChange = type == ResponseAccessibilityEventType.CLICK &&
                    sameInstantResponseSource(event.eventTime, source, tracking.recentContentTimeMs, tracking.recentContentSource)
                accept(type, packageName, time, label)
                if (sameChange) {
                    tracking.pending?.takeIf { it.eventTimeMs == time && it.firstChangeTimeMs == null }?.let {
                        it.firstChangeTimeMs = time
                        it.lastChangeTimeMs = time
                        it.changeEventCount++
                    }
                }
                tracking.recentContentSource?.recycle()
                tracking.recentContentSource = null
                if (type == ResponseAccessibilityEventType.CONTENT_CHANGE && event.eventTime > 0L && tracking.pending == null && source != null) {
                    @Suppress("DEPRECATION")
                    tracking.recentContentSource = AccessibilityNodeInfo.obtain(source)
                    tracking.recentContentTimeMs = time
                }
            } finally { source?.recycle() }
        }
    }

    internal fun accept(
        type: ResponseAccessibilityEventType,
        packageName: String,
        eventTimeMs: Long,
        sourceLabel: String? = null
    ) = synchronized(lock) {
        val tracking = active ?: return@synchronized
        if (!tracking.accepting || eventTimeMs < tracking.minEventTimeMs ||
            packageName != tracking.targetPackage) return@synchronized
        when (type) {
            ResponseAccessibilityEventType.CLICK -> {
                val previous = tracking.pending
                if (previous != null && eventTimeMs - previous.eventTimeMs < CLICK_DEBOUNCE_MS) return@synchronized
                finalizePending(tracking)
                tracking.pending = PendingClick(
                    eventTimeMs = eventTimeMs,
                    clickedAtMs = nowMs(),
                    sourceLabel = sourceLabel?.take(MAX_SOURCE_LABEL_LENGTH)
                )
            }
            ResponseAccessibilityEventType.CONTENT_CHANGE -> {
                val pending = tracking.pending ?: return@synchronized
                if (eventTimeMs < pending.eventTimeMs) return@synchronized
                val lastChange = pending.lastChangeTimeMs
                if (lastChange != null && eventTimeMs - lastChange > tracking.quietPeriodMs) {
                    finalizePending(tracking)
                    return@synchronized
                }
                if (pending.firstChangeTimeMs == null) pending.firstChangeTimeMs = eventTimeMs
                pending.lastChangeTimeMs = eventTimeMs
                pending.changeEventCount += 1
            }
        }
    }

    private fun finalizePending(tracking: ActiveTracking) {
        val pending = tracking.pending ?: return
        tracking.pending = null
        val firstChange = pending.firstChangeTimeMs ?: return
        val lastChange = pending.lastChangeTimeMs ?: firstChange
        tracking.completed += ResponseTimeEventDraft(
            sessionId = tracking.sessionId,
            clickedAtMs = pending.clickedAtMs,
            sourceLabel = pending.sourceLabel,
            responseTimeMs = (firstChange - pending.eventTimeMs).coerceAtLeast(0L),
            refreshTimeMs = (lastChange - pending.eventTimeMs).coerceAtLeast(0L),
            changeEventCount = pending.changeEventCount
        )
    }

    private companion object {
        const val DEFAULT_QUIET_PERIOD_MS = 3_000L
        const val CLICK_DEBOUNCE_MS = 500L
        const val MAX_SOURCE_LABEL_LENGTH = 300
    }
}
