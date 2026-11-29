package com.alipay.pi.testing

/** Bounded single-pointer protocol. Failures make the session terminal and cancel any down pointer. */
internal class LiveInputSession(
    private val display: Display,
    private val startedAtMs: Long,
    private val requireActivityGuard: Boolean = false,
    private val maxHoldMs: Long = DEFAULT_MAX_HOLD_MS,
    private val maxIdleMs: Long? = null,
    private val windowPermits: (List<RawTouchParser.Point>) -> Boolean = { true },
    private val inject: (Action, Int, Int, Long, Long) -> Boolean
) {
    data class Display(val width: Int, val height: Int, val rotation: Int)
    enum class Action { DOWN, MOVE, UP, CANCEL }
    enum class Result { OK, STOPPED, FAILED }

    init {
        require(display.width in 2..16_384 && display.height in 2..16_384 && display.rotation in 0..3)
        require(maxHoldMs in DEFAULT_MAX_HOLD_MS..REPLAY_MAX_HOLD_MS)
        require(maxIdleMs == null || maxIdleMs in 1_000L..30_000L)
    }

    private var expectedSequence = 1L
    private var downAtMs: Long? = null
    private var lastX = 0
    private var lastY = 0
    private var terminal = false
    private var expectedActivity: String? = null
    private var lastCommandMs = startedAtMs

    @Synchronized fun handle(line: String, currentDisplay: Display?, nowMs: Long, currentActivity: String? = null): Result {
        if (terminal) return Result.FAILED
        if (nowMs < startedAtMs || nowMs - startedAtMs > MAX_SESSION_MS ||
            downAtMs?.let { nowMs - it > maxHoldMs || maxIdleMs?.let { idle -> nowMs - lastCommandMs > idle } == true } == true ||
            currentDisplay != display || line.length > MAX_LINE) return fail(nowMs)
        val parts = line.split(' ')
        if (parts.any(String::isEmpty) || parts.size < 2) return fail(nowMs)
        val sequence = parts[1].toLongOrNull() ?: return fail(nowMs)
        if (sequence != expectedSequence || sequence > MAX_EVENTS) return fail(nowMs)
        expectedSequence++
        when (parts[0]) {
            "PING" -> if (parts.size == 2 && (!requireActivityGuard || downAtMs == null || expectedActivity == currentActivity)) {
                lastCommandMs = nowMs; return Result.OK
            } else return fail(nowMs)
            "STOP" -> {
                if (parts.size != 2) return fail(nowMs)
                val cancelled = cancel(nowMs)
                terminal = true
                return if (cancelled) Result.STOPPED else Result.FAILED
            }
            "CHECK" -> {
                if (!requireActivityGuard || downAtMs != null || parts.size != 3 ||
                    !parts[2].matches(Regex("^[0-9a-f]{64}$")) || parts[2] != currentActivity) return fail(nowMs)
                expectedActivity = parts[2]
                return Result.OK
            }
        }
        if (requireActivityGuard && (expectedActivity == null || expectedActivity != currentActivity)) return fail(nowMs)
        if (parts.size != 4) return fail(nowMs)
        val x = parts[2].toIntOrNull()?.takeIf { it in 0 until display.width } ?: return fail(nowMs)
        val y = parts[3].toIntOrNull()?.takeIf { it in 0 until display.height } ?: return fail(nowMs)
        val action = when (parts[0]) {
            "DOWN" -> if (downAtMs == null) Action.DOWN else return fail(nowMs)
            "MOVE" -> if (downAtMs != null) Action.MOVE else return fail(nowMs)
            "UP" -> if (downAtMs != null) Action.UP else return fail(nowMs)
            else -> return fail(nowMs)
        }
        // Code security: reject a covered or unverifiable peer before dispatching the next event.
        val points = if (downAtMs == null) listOf(RawTouchParser.Point(x, y)) else
            listOf(RawTouchParser.Point(lastX, lastY), RawTouchParser.Point(x, y))
        if (!runCatching { windowPermits(points) }.getOrDefault(false)) return fail(nowMs)
        if (action == Action.DOWN) downAtMs = nowMs
        lastX = x; lastY = y
        if (!runCatching { inject(action, x, y, downAtMs!!, nowMs) }.getOrDefault(false)) return fail(nowMs)
        lastCommandMs = nowMs
        if (action == Action.UP) { downAtMs = null; expectedActivity = null }
        return Result.OK
    }

    /** Called by watchdog even when the input stream is silent. */
    @Synchronized fun expire(nowMs: Long, currentDisplay: Display? = display, currentActivity: String? = null): Boolean {
        if (terminal) return false
        if (currentDisplay != display || (requireActivityGuard && downAtMs != null && currentActivity != expectedActivity) ||
            nowMs < startedAtMs || nowMs - startedAtMs > MAX_SESSION_MS ||
            downAtMs?.let { nowMs - it > maxHoldMs || maxIdleMs?.let { idle -> nowMs - lastCommandMs > idle } == true ||
                !runCatching { windowPermits(listOf(RawTouchParser.Point(lastX, lastY))) }.getOrDefault(false) } == true) {
            fail(nowMs)
            return true
        }
        return false
    }

    @Synchronized fun close(nowMs: Long): Boolean {
        if (terminal) return downAtMs == null
        terminal = true
        return cancel(nowMs)
    }

    private fun fail(nowMs: Long): Result { terminal = true; cancel(nowMs); return Result.FAILED }

    private fun cancel(nowMs: Long): Boolean {
        val down = downAtMs ?: return true
        val cancelled = runCatching { inject(Action.CANCEL, lastX, lastY, down, nowMs) }.getOrDefault(false)
        if (cancelled) downAtMs = null
        return cancelled
    }

    companion object {
        const val MAX_LINE = 80
        private const val MAX_EVENTS = 100_000L
        const val DEFAULT_MAX_HOLD_MS = 30_000L
        const val REPLAY_MAX_HOLD_MS = 32_000L
        private const val MAX_SESSION_MS = 30 * 60_000L
    }
}
