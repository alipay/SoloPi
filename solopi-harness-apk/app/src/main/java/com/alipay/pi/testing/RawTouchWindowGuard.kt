package com.alipay.pi.testing

/** Conservative screen-space check: the full gesture must belong to the active window. */
internal object RawTouchWindowGuard {
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val valid: Boolean get() = left < right && top < bottom
    }

    data class Window(val id: Int, val layer: Int, val active: Boolean, val inputMethod: Boolean, val bounds: Bounds)

    fun permits(windows: List<Window>, points: List<RawTouchParser.Point>): Boolean {
        if (points.isEmpty() || windows.any { it.inputMethod }) return false
        val active = windows.singleOrNull { it.active } ?: return false
        if (!active.bounds.valid) return false
        val left = points.minOf { it.x }
        val top = points.minOf { it.y }
        val right = points.maxOf { it.x }
        val bottom = points.maxOf { it.y }
        if (left < active.bounds.left || top < active.bounds.top ||
            right >= active.bounds.right || bottom >= active.bounds.bottom) return false
        return windows.filter { it.id != active.id && it.layer >= active.layer }.none { window ->
            val bounds = window.bounds
            !bounds.valid || (left < bounds.right && right >= bounds.left && top < bounds.bottom && bottom >= bounds.top)
        }
    }
}
