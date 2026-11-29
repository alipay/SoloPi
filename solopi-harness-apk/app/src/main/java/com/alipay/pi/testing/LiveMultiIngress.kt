package com.alipay.pi.testing

/** Bounded pre-queue reduction; callers serialize access via these methods. */
internal class LiveMultiIngress(
    private val emit: (LiveMultiTouchFrameParser.Frame, LiveMultiPointerTracker.Event) -> Boolean
) {
    private var currentFrame: LiveMultiTouchFrameParser.Frame? = null
    private var pendingEvent: LiveMultiPointerTracker.Event? = null
    private var pendingFrame: LiveMultiTouchFrameParser.Frame? = null
    private val timing = LiveMultiTiming()
    private val coalescer = LiveMultiMoveCoalescer { event ->
        if (event.action == LiveMultiPointerTracker.Action.MOVE) timing.mark(LiveMultiTiming.Stage.INGRESS_MOVE)
        val isPending = event === pendingEvent
        val frame = if (isPending) pendingFrame else currentFrame
        val accepted = frame?.let { emit(it, event) } == true
        if (isPending) { pendingEvent = null; pendingFrame = null }
        accepted
    }
    private var closed = false

    @Synchronized fun offer(frame: LiveMultiTouchFrameParser.Frame, events: List<LiveMultiPointerTracker.Event>): Boolean {
        if (closed || events.isEmpty() || frame.earliestDownMs == null) return false
        currentFrame = frame
        for (event in events) {
            if (event.action == LiveMultiPointerTracker.Action.MOVE) timing.mark(LiveMultiTiming.Stage.INPUT_MOVE)
            if (!coalescer.offer(event)) return false
            if (event.action == LiveMultiPointerTracker.Action.MOVE) {
                pendingEvent = event
                pendingFrame = frame
            }
        }
        return true
    }

    @Synchronized fun flush(): Boolean = !closed && coalescer.flush()

    @Synchronized fun close() {
        closed = true
        currentFrame = null
        pendingEvent = null
        pendingFrame = null
        timing.report()
    }
}
