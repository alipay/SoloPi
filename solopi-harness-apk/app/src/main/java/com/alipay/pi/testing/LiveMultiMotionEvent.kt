package com.alipay.pi.testing

import android.view.InputDevice
import android.view.MotionEvent

/** Constructs a touch event from an already validated peer session transition. */
internal object LiveMultiMotionEvent {
    fun obtain(action: LiveMultiPointerTracker.Action, actionIndex: Int, pointers: List<LiveMultiPointerTracker.Pointer>,
               downAt: Long, now: Long): MotionEvent {
        require(pointers.size in 1..2 && actionIndex in pointers.indices && downAt >= 0 && now >= downAt)
        require(pointers.map { it.id } == pointers.map { it.id }.distinct().sorted() && pointers.all { it.id in 0..1 })
        val androidAction = when (action) {
            LiveMultiPointerTracker.Action.DOWN -> { require(pointers.size == 1 && actionIndex == 0); MotionEvent.ACTION_DOWN }
            LiveMultiPointerTracker.Action.MOVE -> { require(actionIndex == 0); MotionEvent.ACTION_MOVE }
            LiveMultiPointerTracker.Action.UP -> { require(pointers.size == 1 && actionIndex == 0); MotionEvent.ACTION_UP }
            LiveMultiPointerTracker.Action.POINTER_DOWN -> {
                require(pointers.size == 2)
                MotionEvent.ACTION_POINTER_DOWN or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            LiveMultiPointerTracker.Action.POINTER_UP -> {
                require(pointers.size == 2)
                MotionEvent.ACTION_POINTER_UP or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            LiveMultiPointerTracker.Action.CANCEL -> { require(actionIndex == 0); MotionEvent.ACTION_CANCEL }
        }
        val properties = pointers.map { pointer -> MotionEvent.PointerProperties().apply {
            id = pointer.id; toolType = MotionEvent.TOOL_TYPE_FINGER
        } }.toTypedArray()
        val coordinates = pointers.map { pointer -> MotionEvent.PointerCoords().apply {
            x = pointer.x.toFloat(); y = pointer.y.toFloat(); pressure = 1f; size = 1f
        } }.toTypedArray()
        return MotionEvent.obtain(downAt, now, androidAction, pointers.size, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }
}
