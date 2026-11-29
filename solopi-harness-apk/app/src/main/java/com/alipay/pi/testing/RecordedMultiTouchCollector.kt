package com.alipay.pi.testing

/** Collects validated pointer transitions for one gesture; raw device identifiers are not retained. */
internal class RecordedMultiTouchCollector {
    data class Pointer(val id: Int, val x: Int, val y: Int)
    data class Sample(val action: LiveMultiPointerTracker.Action, val actionIndex: Int, val offsetMs: Long, val pointers: List<Pointer>)
    sealed interface Result {
        data class Complete(val samples: List<Sample>) : Result
        data object SingleTouch : Result
        data object Rejected : Result
    }

    private val samples = mutableListOf<Sample>()
    private var start: Long? = null
    private var last: Long? = null
    private var rejected = false
    private var multiTouch = false

    fun accept(event: LiveMultiPointerTracker.Event): Result? {
        if (start == null) {
            if (event.action != LiveMultiPointerTracker.Action.DOWN) return Result.Rejected
            start = event.timeMs
        }
        val offset = event.timeMs - requireNotNull(start)
        // Code security: bound memory and discard the entire gesture on malformed input.
        if (event.action == LiveMultiPointerTracker.Action.CANCEL || offset !in 0..MAX_DURATION_MS ||
            last?.let { event.timeMs < it } == true || event.pointers.size !in 1..2 ||
            event.actionIndex !in event.pointers.indices || samples.size >= MAX_SAMPLES) rejected = true
        last = event.timeMs
        if (event.pointers.size == 2) multiTouch = true
        if (!rejected) samples += Sample(event.action, event.actionIndex, offset,
            event.pointers.map { Pointer(it.id, it.x, it.y) })
        if (event.action != LiveMultiPointerTracker.Action.UP && event.action != LiveMultiPointerTracker.Action.CANCEL) return null
        val result = when {
            rejected -> Result.Rejected
            !multiTouch -> Result.SingleTouch
            else -> Result.Complete(samples.toList())
        }
        samples.clear(); start = null; last = null; rejected = false; multiTouch = false
        return result
    }

    private companion object {
        const val MAX_DURATION_MS = 30_000L
        const val MAX_SAMPLES = 4096
    }
}
