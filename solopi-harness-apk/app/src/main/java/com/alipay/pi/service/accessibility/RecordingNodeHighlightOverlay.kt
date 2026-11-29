package com.alipay.pi.service.accessibility

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** Highlights a selected node and touch point without receiving input. */
internal class RecordingNodeHighlightOverlay(private val service: AccessibilityCoreService) {
    private val manager = service.getSystemService(WindowManager::class.java)
    private var view: View? = null

    fun show(pick: RecordingNodePickerOverlay.Pick) {
        hide()
        val bounds = pick.selection.node.bounds
        if (!bounds.valid || !bounds.contains(pick.x, pick.y)) return
        val marker = object : View(service) {
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(80, 238, 64, 53) }
            private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 64, 129) }
            override fun onDraw(canvas: Canvas) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
                canvas.drawCircle((pick.x - bounds.left).toFloat(), (pick.y - bounds.top).toFloat(), 6f * resources.displayMetrics.density, dot)
            }
        }
        val params = WindowManager.LayoutParams(bounds.right - bounds.left, bounds.bottom - bounds.top,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bounds.left
            y = bounds.top
        }
        if (runCatching { manager.addView(marker, params) }.isSuccess) view = marker
    }

    fun hide() {
        view?.let { runCatching { manager.removeViewImmediate(it) } }
        view = null
    }
}
