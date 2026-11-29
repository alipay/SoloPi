package com.alipay.pi.service.accessibility

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View

/** Isolated test surface; logs event types only, never coordinates or text. */
class LiveTouchFixtureActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(object : View(this) {
            private var lastSeparation: Float? = null
            private var narrowed = false
            override fun onTouchEvent(event: MotionEvent): Boolean {
                Log.i("LiveTouchFixture", MotionEvent.actionToString(event.actionMasked))
                val ids = if (event.pointerCount > 1) "${event.getPointerId(0)},${event.getPointerId(1)}" else "${event.getPointerId(0)}"
                Log.i("LiveMultiTouchFixture", "action=${event.actionMasked} index=${event.actionIndex} ids=$ids down=${event.downTime}")
                if (intent.getBooleanExtra("verify_pinch_reversal", false) && event.pointerCount == 2 &&
                    (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE)) {
                    val dx = event.getX(0) - event.getX(1); val dy = event.getY(0) - event.getY(1)
                    val separation = dx * dx + dy * dy
                    val previous = lastSeparation
                    if (previous != null && separation < previous) narrowed = true
                    if (previous != null && narrowed && separation > previous) Log.i("LiveMultiTouchFixture", "pinch_reversal=true")
                    lastSeparation = separation
                }
                return true
            }
        })
    }
}
