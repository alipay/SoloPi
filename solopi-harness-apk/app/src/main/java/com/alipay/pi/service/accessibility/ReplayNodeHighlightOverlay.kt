package com.alipay.pi.service.accessibility

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** Non-interactive accessibility overlay matching SoloPi's bounded replay-node outline. */
internal class ReplayNodeHighlightOverlay(
    private val service: AccessibilityCoreService
) {
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private var view: View? = null

    fun show(bounds: Rect): Boolean {
        hide()
        if (bounds.isEmpty || bounds.width() <= 0 || bounds.height() <= 0) return false

        val outline = object : View(service) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(33, 150, 243)
                style = Paint.Style.STROKE
                strokeWidth = 4f * resources.displayMetrics.density
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val inset = paint.strokeWidth / 2f
                canvas.drawRect(inset, inset, width - inset, height - inset, paint)
            }
        }
        val params = WindowManager.LayoutParams(
            bounds.width(),
            bounds.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bounds.left
            y = bounds.top
        }
        return runCatching {
            windowManager.addView(outline, params)
            view = outline
            true
        }.getOrDefault(false)
    }

    fun hide() {
        view?.let { current -> runCatching { windowManager.removeViewImmediate(current) } }
        view = null
    }

    fun destroy() = hide()
}
