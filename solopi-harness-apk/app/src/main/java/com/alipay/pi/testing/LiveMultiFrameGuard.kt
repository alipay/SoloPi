package com.alipay.pi.testing

/** Checks every contact and its previous position before forwarding a complete input frame. */
internal class LiveMultiFrameGuard(
    private val permits: (List<RawTouchParser.Point>) -> Boolean,
    private val checkActivity: () -> Boolean,
    private val forward: (LiveMultiPointerTracker.Event) -> Boolean
) {
    private var active = emptyList<LiveMultiPointerTracker.Pointer>()
    private var gestureEpoch: Long? = null
    private var failed = false

    /** Call serially. A false result requires the caller to close every peer. */
    fun accept(frame: LiveMultiTouchFrameParser.Frame, events: List<LiveMultiPointerTracker.Event>,
               epoch: Long, lastWindowChangeMs: Long, stillCurrent: () -> Boolean): Boolean {
        if (failed) return false
        fun reject(): Boolean { failed = true; return false }
        if (events.isEmpty() || frame.earliestDownMs == null || lastWindowChangeMs >= frame.earliestDownMs || !stillCurrent()) return reject()
        for (event in events) {
            if (event.action == LiveMultiPointerTracker.Action.CANCEL) return reject()
            if (event.action == LiveMultiPointerTracker.Action.DOWN) {
                if (active.isNotEmpty()) return reject()
                gestureEpoch = epoch
            } else if (active.isEmpty() || gestureEpoch != epoch) return reject()
            val points = (active + event.pointers).map { RawTouchParser.Point(it.x, it.y) }
            if (!permits(points) || !stillCurrent()) return reject()
            if (event.action == LiveMultiPointerTracker.Action.DOWN && (!checkActivity() || !stillCurrent())) return reject()
            if (!forward(event)) return reject()
            active = when (event.action) {
                LiveMultiPointerTracker.Action.POINTER_UP -> event.pointers.filterIndexed { index, _ -> index != event.actionIndex }
                LiveMultiPointerTracker.Action.UP -> emptyList()
                LiveMultiPointerTracker.Action.CANCEL -> return reject()
                else -> event.pointers
            }
            if (active.isEmpty()) gestureEpoch = null
        }
        return true
    }
}
