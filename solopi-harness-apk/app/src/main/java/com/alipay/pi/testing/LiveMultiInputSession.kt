package com.alipay.pi.testing

/** From-peer validation for a two-pointer session. Transport and platform injection are separate. */
internal class LiveMultiInputSession(
    private val display: LiveInputSession.Display,
    private val startedAtMs: Long,
    private val windowPermits: (List<RawTouchParser.Point>) -> Boolean,
    private val inject: (LiveMultiPointerTracker.Action, Int, List<LiveMultiPointerTracker.Pointer>, Long, Long) -> Boolean
) {
    private var expectedSequence = 1L
    private var active = emptyList<LiveMultiPointerTracker.Pointer>()
    private var downAt: Long? = null
    private var lastEventMs = startedAtMs
    private var activity: String? = null
    private var terminal = false

    init { require(display.width in 2..16_384 && display.height in 2..16_384 && display.rotation in 0..3) }

    @Synchronized fun checkActivity(digest: String, observed: String?): Boolean {
        if (terminal || active.isNotEmpty() || !digest.matches(Regex("^[0-9a-f]{64}$")) || digest != observed) return false
        activity = digest
        return true
    }

    @Synchronized fun handle(sequence: Long, action: LiveMultiPointerTracker.Action, actionIndex: Int,
                             pointers: List<LiveMultiPointerTracker.Pointer>, nowMs: Long,
                             currentDisplay: LiveInputSession.Display?, currentActivity: String?): Boolean {
        if (terminal) return false
        if (nowMs < lastEventMs || nowMs - startedAtMs > 30 * 60_000L ||
            downAt?.let { nowMs < it || nowMs - it > LiveInputSession.DEFAULT_MAX_HOLD_MS } == true ||
            currentDisplay != display || activity == null || activity != currentActivity || sequence != expectedSequence ||
            sequence > 100_000 || pointers.isEmpty() || pointers.size > 2 || actionIndex !in pointers.indices ||
            pointers.map { it.id } != pointers.map { it.id }.distinct().sorted() ||
            pointers.any { it.id !in 0..1 || it.x !in 0 until display.width || it.y !in 0 until display.height }) return fail(nowMs)
        expectedSequence++
        val ids = pointers.map { it.id }
        val oldIds = active.map { it.id }
        if (pointers.any { current -> active.firstOrNull { it.id == current.id }?.let {
                it.slot != current.slot || it.trackingId != current.trackingId
            } == true }) return fail(nowMs)
        val valid = when (action) {
            LiveMultiPointerTracker.Action.DOWN -> active.isEmpty() && pointers.size == 1 && actionIndex == 0
            LiveMultiPointerTracker.Action.POINTER_DOWN -> active.size == 1 && pointers.size == 2 &&
                ids.filterIndexed { index, _ -> index != actionIndex } == oldIds
            LiveMultiPointerTracker.Action.MOVE -> active.isNotEmpty() && ids == oldIds && actionIndex == 0
            LiveMultiPointerTracker.Action.POINTER_UP -> active.size == 2 && ids == oldIds
            LiveMultiPointerTracker.Action.UP -> active.size == 1 && ids == oldIds && actionIndex == 0
            LiveMultiPointerTracker.Action.CANCEL -> false // cancellation is performed by stop/failure
        }
        if (!valid) return fail(nowMs)
        lastEventMs = nowMs
        val points = (active + pointers).map { RawTouchParser.Point(it.x, it.y) }
        if (!runCatching { windowPermits(points) }.getOrDefault(false)) return fail(nowMs)
        if (action == LiveMultiPointerTracker.Action.DOWN) downAt = nowMs
        // Keep all potentially injected pointers for a cancellation if the dispatch outcome is uncertain.
        active = pointers
        if (!runCatching { inject(action, actionIndex, pointers, requireNotNull(downAt), nowMs) }.getOrDefault(false)) return fail(nowMs)
        when (action) {
            LiveMultiPointerTracker.Action.POINTER_UP -> active = pointers.filterIndexed { index, _ -> index != actionIndex }
            LiveMultiPointerTracker.Action.UP -> { active = emptyList(); downAt = null; activity = null }
            else -> Unit
        }
        return true
    }

    @Synchronized fun close(nowMs: Long): Boolean {
        terminal = true
        return cancel(nowMs)
    }

    @Synchronized fun expire(nowMs: Long, currentDisplay: LiveInputSession.Display?, currentActivity: String?): Boolean {
        if (terminal) return false
        if (nowMs < lastEventMs || nowMs - startedAtMs > 30 * 60_000L || currentDisplay != display ||
            (active.isNotEmpty() && (currentActivity != activity || downAt?.let { nowMs - it > LiveInputSession.DEFAULT_MAX_HOLD_MS } == true ||
                !runCatching { windowPermits(active.map { RawTouchParser.Point(it.x, it.y) }) }.getOrDefault(false)))) {
            fail(nowMs)
            return true
        }
        return false
    }

    private fun fail(nowMs: Long): Boolean { terminal = true; cancel(nowMs); return false }
    private fun cancel(nowMs: Long): Boolean {
        val started = downAt ?: return true
        val stopped = runCatching { inject(LiveMultiPointerTracker.Action.CANCEL, 0, active, started, maxOf(started, lastEventMs, nowMs)) }.getOrDefault(false)
        if (stopped) { active = emptyList(); downAt = null }
        return stopped
    }
}
