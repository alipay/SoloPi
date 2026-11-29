package com.alipay.pi.testing

internal class LegacyScrollDirectionTracker {
    data class Identity(val packageName: String, val windowId: Int, val resourceId: String, val className: String,
                        val left: Int, val top: Int, val right: Int, val bottom: Int)
    private data class Sample(val identity: Identity, val time: Long, val x: Int, val y: Int, val maxX: Int, val maxY: Int,
                              val first: Int, val last: Int, val count: Int)
    private var previous: Sample? = null

    fun reset() { previous = null }

    fun observe(identity: Identity?, time: Long, x: Int, y: Int, maxX: Int, maxY: Int,
                first: Int = -1, last: Int = -1, count: Int = -1): String? {
        val pixelsValid = x >= 0 && y >= 0 && maxX >= 0 && maxY >= 0 && x <= maxX && y <= maxY
        val indicesValid = identity?.className == "android.widget.ListView" && count > 0 && first >= 0 && first <= last && last < count
        if (identity == null || identity.windowId < 0 || identity.resourceId.isBlank() || identity.className.isBlank() ||
            identity.right <= identity.left || identity.bottom <= identity.top || time <= 0 ||
            (!pixelsValid && !indicesValid)) {
            reset()
            return null
        }
        val current = Sample(identity, time, x, y, maxX, maxY, first, last, count)
        val old = previous
        previous = current
        if (old == null || old.identity != identity || time <= old.time || time - old.time > 1_500) return null
        if (pixelsValid && old.x >= 0 && old.y >= 0 && old.maxX == maxX && old.maxY == maxY && old.x <= maxX && old.y <= maxY) {
            scrollDirectionFromDeltas(x - old.x, y - old.y)?.let { return it }
        }
        if (!indicesValid || old.count != count || old.first < 0 || old.first > old.last || old.last >= count) return null
        val firstDelta = first - old.first
        val lastDelta = last - old.last
        return when {
            firstDelta >= 0 && lastDelta >= 0 && (firstDelta > 0 || lastDelta > 0) -> "up"
            firstDelta <= 0 && lastDelta <= 0 && (firstDelta < 0 || lastDelta < 0) -> "down"
            else -> null
        }
    }
}
