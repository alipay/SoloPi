package com.alipay.pi.testing

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.alipay.pi.R

/** A single stop control kept outside the captured target gesture. */
internal class ManualResponseOverlay(private val context: Context) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private var view: TextView? = null

    fun show(onStop: () -> Unit) {
        check(Settings.canDrawOverlays(context)) { "Overlay permission required" }
        val control = TextView(context).apply {
            text = context.getString(R.string.screen_record_manual_stop)
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(android.graphics.Color.rgb(45, 48, 52))
            setPadding(24, 18, 24, 18)
            setOnClickListener { onStop() }
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.RIGHT; y = 160 }
        manager.addView(control, params)
        view = control
    }

    fun overlaps(points: List<RawTouchParser.Point>): Boolean {
        val control = view ?: return true
        if (!control.isAttachedToWindow || control.width <= 0 || control.height <= 0 || points.isEmpty()) return true
        val location = IntArray(2).also(control::getLocationOnScreen)
        val rect = Rect(location[0], location[1], location[0] + control.width, location[1] + control.height)
        val left = points.minOf { it.x }; val top = points.minOf { it.y }
        val right = points.maxOf { it.x }; val bottom = points.maxOf { it.y }
        return left < rect.right && right >= rect.left && top < rect.bottom && bottom >= rect.top
    }

    fun isAvailable(): Boolean = view?.let { it.isAttachedToWindow && it.width > 0 && it.height > 0 } == true

    fun showFailure() { view?.text = context.getString(R.string.screen_record_manual_failed_stop) }

    fun dismiss() { view?.let { runCatching { manager.removeView(it) } }; view = null }
}
