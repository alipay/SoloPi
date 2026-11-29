package com.alipay.pi.service.accessibility

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/** Draws one path over the current screen image; points are relative to the full image. */
internal class RecordingGesturePad(context: Context, private val bitmap: Bitmap) : View(context) {
    private val imageRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED; strokeWidth = 3 * resources.displayMetrics.density; style = Paint.Style.STROKE }
    private val path = Path()
    private val points = ArrayList<PointF>()
    private var valid = false

    fun gesture(): List<Map<String, Float>>? = points.takeIf { valid && it.size >= 2 }?.map { mapOf("x" to it.x, "y" to it.y) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        val w = bitmap.width * scale; val h = bitmap.height * scale
        imageRect.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(bitmap, null, imageRect, null)
        canvas.drawPath(path, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { points.clear(); path.reset(); valid = imageRect.contains(event.x, event.y); if (valid) add(event.x, event.y); invalidate(); return true }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> { valid = false; points.clear(); path.reset(); invalidate(); return true }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (valid && imageRect.contains(event.x, event.y)) add(event.x, event.y) else valid = false
                invalidate(); return true
            }
        }
        return true
    }

    private fun add(x: Float, y: Float) {
        val p = PointF(((x - imageRect.left) / imageRect.width()).coerceIn(0f, 0.999999f),
            ((y - imageRect.top) / imageRect.height()).coerceIn(0f, 0.999999f))
        if (points.isEmpty()) { path.moveTo(x, y); points.add(p); return }
        val previous = points.last()
        if (kotlin.math.abs(p.x - previous.x) + kotlin.math.abs(p.y - previous.y) < 0.005f) return
        if (points.size == PhoneActionSupport.MAX_GESTURE_POINTS) {
            val reduced = points.filterIndexed { index, _ -> index % 2 == 0 || index == points.lastIndex }
            points.clear(); points.addAll(reduced)
        }
        points.add(p)
        path.reset()
        points.forEachIndexed { index, point ->
            val px = imageRect.left + point.x * imageRect.width(); val py = imageRect.top + point.y * imageRect.height()
            if (index == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
    }
}
