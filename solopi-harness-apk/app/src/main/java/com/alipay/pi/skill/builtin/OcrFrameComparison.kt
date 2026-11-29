package com.alipay.pi.skill.builtin

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect

/** Compare exactly the pixels available to OCR, after validating that protected bounds did not change. */
internal fun sameOcrFrame(
    before: Bitmap,
    after: Bitmap,
    beforeProtected: List<Rect> = emptyList(),
    afterProtected: List<Rect> = emptyList(),
): Boolean {
    if (before.isRecycled || after.isRecycled || before.width != after.width || before.height != after.height ||
        beforeProtected != afterProtected) return false
    if (beforeProtected.isEmpty()) return before.sameAs(after)
    if (beforeProtected.any { it.isEmpty || it.left < 0 || it.top < 0 || it.right > before.width || it.bottom > before.height }) {
        return false
    }
    val first = before.copy(Bitmap.Config.ARGB_8888, true) ?: return false
    val second = after.copy(Bitmap.Config.ARGB_8888, true)
    if (second == null) {
        first.recycle()
        return false
    }
    return try {
        val paint = Paint().apply { color = Color.BLACK }
        val firstCanvas = Canvas(first)
        val secondCanvas = Canvas(second)
        beforeProtected.forEach { bounds ->
            firstCanvas.drawRect(bounds, paint)
            secondCanvas.drawRect(bounds, paint)
        }
        first.sameAs(second)
    } finally {
        first.recycle()
        second.recycle()
    }
}
