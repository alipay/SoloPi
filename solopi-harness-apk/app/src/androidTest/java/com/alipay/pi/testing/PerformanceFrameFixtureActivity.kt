package com.alipay.pi.testing

import android.app.Activity
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.PopupWindow

/** Continuously renders an isolated test surface, optionally delaying every fourth frame. */
class PerformanceFrameFixtureActivity : Activity() {
    private var popup: PopupWindow? = null
    private var delayMs = 0L

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        delayMs = boundedDelay(intent)
        val content = frameView()
        setContentView(content)
        if (intent.getBooleanExtra("two_windows", false)) {
            content.post {
                popup = PopupWindow(frameView(false), 360, 360, false).also {
                    it.showAtLocation(content, Gravity.TOP or Gravity.END, 0, 0)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        delayMs = boundedDelay(intent)
    }

    private fun boundedDelay(intent: Intent?): Long {
        val requested = intent?.getLongExtra("slow_frame_ms", 0L) ?: 0L
        return if (requested < 0L) 0L else if (requested > 200L) 200L else requested
    }

    private fun frameView(useDelay: Boolean = true): View = object : View(this) {
            private val paint = Paint()
            private var frame = 0

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                canvas.drawColor(Color.WHITE)
                paint.color = if (frame % 2 == 0) Color.BLUE else Color.RED
                canvas.drawRect(80f, 80f, 500f, 500f, paint)
                if (useDelay && delayMs > 0 && frame % 4 == 0) SystemClock.sleep(delayMs)
                frame++
                if (useDelay && frame % 20 == 0) Log.i("PerformanceFrameFixture", "frames=$frame delay=$delayMs")
                postInvalidateOnAnimation()
            }
        }

    override fun onDestroy() {
        popup?.dismiss()
        popup = null
        super.onDestroy()
    }
}
