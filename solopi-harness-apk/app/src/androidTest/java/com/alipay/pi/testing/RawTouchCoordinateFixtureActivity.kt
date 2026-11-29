package com.alipay.pi.testing

import android.app.Activity
import android.os.Bundle
import android.view.MotionEvent
import android.view.InputDevice
import android.view.View
import android.widget.TextView
import android.util.Log

/** Test-only surface for comparing synthetic screen coordinates with recorded gestures. */
class RawTouchCoordinateFixtureActivity : Activity() {
    private var startX = 0
    private var startY = 0
    private var downs = 0
    private var moves = 0
    private var cornerSeen = false
    private var downTime = 0L
    private var stableDownTime = true

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val label = TextView(this)
        label.text = "Waiting for test touch"
        label.textSize = 24f
        label.setOnTouchListener { _: View, event: MotionEvent ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX.toInt()
                    startY = event.rawY.toInt()
                    val source = InputDevice.getDevice(event.deviceId)?.name
                    // Code security: test diagnostics only accept the explicitly named synthetic device.
                    if (intent.getBooleanExtra("synthetic_probe", false) && source != null && source.equals("solopi-protocol-a-test")) {
                        Log.i("SoloPiSyntheticTouch", "down $startX,$startY")
                    }
                    downs++
                    downTime = event.downTime
                }
                MotionEvent.ACTION_MOVE -> {
                    moves++
                    if (event.rawX in 580f..620f && event.rawY in 380f..420f) cornerSeen = true
                    if (event.downTime != downTime) stableDownTime = false
                }
                MotionEvent.ACTION_UP -> {
                    if (event.downTime != downTime) stableDownTime = false
                    val trace = if (intent.getBooleanExtra("trace", false))
                        " downs=$downs moves=$moves corner=$cornerSeen stableDownTime=$stableDownTime" else ""
                    label.text = "Touch $startX,$startY to ${event.rawX.toInt()},${event.rawY.toInt()}$trace"
                    val source = InputDevice.getDevice(event.deviceId)?.name
                    // Code security: never emit real touchscreen events from this opt-in fixture.
                    if (intent.getBooleanExtra("synthetic_probe", false) && source != null && source.equals("solopi-protocol-a-test")) {
                        Log.i("SoloPiSyntheticTouch", "touch $startX,$startY to ${event.rawX.toInt()},${event.rawY.toInt()}")
                    }
                }
            }
            true
        }
        setContentView(label)
    }
}
