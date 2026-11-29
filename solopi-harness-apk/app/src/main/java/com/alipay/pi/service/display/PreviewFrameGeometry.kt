package com.alipay.pi.service.display

internal data class PreviewFrameGeometry(val width: Int, val height: Int, val rotation: Int) {
    val rotatedWidth: Int get() = if (rotation == 1 || rotation == 3) height else width
    val rotatedHeight: Int get() = if (rotation == 1 || rotation == 3) width else height

    fun size(shortSide: Int): Pair<Int, Int> {
        val short = minOf(rotatedWidth, rotatedHeight, shortSide).coerceAtLeast(1)
        return if (rotatedWidth <= rotatedHeight) short to (rotatedHeight.toLong() * short / rotatedWidth).toInt().coerceAtLeast(1)
        else (rotatedWidth.toLong() * short / rotatedHeight).toInt().coerceAtLeast(1) to short
    }
}
