package com.alipay.pi.testing

/** Coalesces only moves whose full observed path is covered by the peer's endpoint rectangle. */
internal class LiveMultiMoveCoalescer(private val send: (LiveMultiPointerTracker.Event) -> Boolean) {
    private var anchor: List<LiveMultiPointerTracker.Pointer> = emptyList()
    private var pending: LiveMultiPointerTracker.Event? = null
    private var bounds: Bounds? = null
    private var pointerBounds: List<Bounds>? = null
    private var failed = false
    val hasPending: Boolean get() = pending != null

    private data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun add(p: LiveMultiPointerTracker.Pointer) = Bounds(minOf(left, p.x), minOf(top, p.y), maxOf(right, p.x), maxOf(bottom, p.y))
        fun coveredBy(other: Bounds) =
            left >= other.left && right <= other.right && top >= other.top && bottom <= other.bottom
        fun coveredByWithTolerance(other: Bounds) =
            left.toLong() >= other.left.toLong() - 2 && right.toLong() <= other.right.toLong() + 2 &&
                top.toLong() >= other.top.toLong() - 2 && bottom.toLong() <= other.bottom.toLong() + 2
        companion object {
            fun of(points: List<LiveMultiPointerTracker.Pointer>): Bounds {
                val first = points.first()
                return points.drop(1).fold(Bounds(first.x, first.y, first.x, first.y)) { result, point -> result.add(point) }
            }
        }
    }
    private fun sameIdentity(a: List<LiveMultiPointerTracker.Pointer>, b: List<LiveMultiPointerTracker.Pointer>) =
        a.size == b.size && a.zip(b).all { (x, y) -> x.id == y.id && x.slot == y.slot && x.trackingId == y.trackingId }

    /** Call serially; false means the entire session must be stopped. */
    fun offer(event: LiveMultiPointerTracker.Event): Boolean {
        if (failed) return false
        if (event.action != LiveMultiPointerTracker.Action.MOVE) {
            if (!flush()) return false
            if (!send(event)) { failed = true; return false }
            anchor = when (event.action) {
                LiveMultiPointerTracker.Action.UP, LiveMultiPointerTracker.Action.CANCEL -> emptyList()
                LiveMultiPointerTracker.Action.POINTER_UP -> event.pointers.filterIndexed { index, _ -> index != event.actionIndex }
                else -> event.pointers
            }
            return true
        }
        if (anchor.isEmpty() || !sameIdentity(anchor, event.pointers)) { failed = true; return false }
        val current = pending
        if (current != null) {
            val coversCombined = requireNotNull(bounds).coveredBy(Bounds.of(anchor + event.pointers))
            val coversEach = requireNotNull(pointerBounds).indices.all { index ->
                requireNotNull(pointerBounds)[index].coveredByWithTolerance(Bounds.of(listOf(anchor[index], event.pointers[index])))
            }
            if ((!coversCombined || !coversEach) && !flush()) return false
        }
        bounds = event.pointers.fold(bounds ?: Bounds.of(event.pointers)) { result, point -> result.add(point) }
        pointerBounds = event.pointers.mapIndexed { index, point ->
            pointerBounds?.get(index)?.add(point) ?: Bounds.of(listOf(point))
        }
        pending = event
        return true
    }

    /** Emit pending motion at the latency deadline or before a pointer transition. */
    fun flush(): Boolean {
        if (failed) return false
        val event = pending ?: return true
        if (!send(event)) { failed = true; return false }
        anchor = event.pointers
        pending = null
        bounds = null
        pointerBounds = null
        return true
    }
}
