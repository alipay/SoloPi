package com.alipay.pi.testing

/** Maps a primary display point to the current peer display without guessing orientation. */
internal object LiveTouchMapper {
    data class Point(val x: Int, val y: Int)

    fun map(x: Int, y: Int, source: LiveInputSession.Display, target: LiveInputSession.Display): Point? {
        if (source.width !in 2..16_384 || source.height !in 2..16_384 ||
            target.width !in 2..16_384 || target.height !in 2..16_384 ||
            source.rotation !in 0..3 || target.rotation != source.rotation ||
            x !in 0 until source.width || y !in 0 until source.height) return null
        fun scale(value: Int, from: Int, to: Int): Int =
            ((value.toLong() * (to - 1) + (from - 1) / 2) / (from - 1)).toInt()
        return Point(scale(x, source.width, target.width), scale(y, source.height, target.height))
    }
}
