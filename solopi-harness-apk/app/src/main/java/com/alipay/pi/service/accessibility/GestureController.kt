package com.alipay.pi.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Controller for performing gesture operations via accessibility service.
 * Supports click, long click, swipe, multi-point gestures, pinch, and text input.
 */
open class GestureController {

    /** Rejected means the platform did not accept the gesture; interrupted may have had a partial effect. */
    enum class GestureOutcome { COMPLETED, REJECTED, INTERRUPTED }

    companion object {
        private const val TAG = "GestureController"
    }

    private val handler = Handler(Looper.getMainLooper())

    fun setFocusedText(text: String, callback: ((Boolean) -> Unit)? = null, displayId: Int = Display.DEFAULT_DISPLAY) {
        val root = AccessibilityCoreService.instance?.getActiveWindowRoot(displayId)
        if (root == null) { callback?.invoke(false); return }
        try {
            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (node == null) { callback?.invoke(false); return }
            try {
                val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
                callback?.invoke(node.isEditable && node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            } finally { node.recycle() }
        } finally { root.recycle() }
    }

    /**
     * Perform a click gesture at the specified coordinates.
     * @param x X coordinate in pixels
     * @param y Y coordinate in pixels
     * @param callback Result callback: true if gesture completed, false if cancelled
     */
    fun click(x: Int, y: Int, callback: ((Boolean) -> Unit)? = null, displayId: Int = Display.DEFAULT_DISPLAY) {
        clickWithOutcome(x, y, { callback?.invoke(it == GestureOutcome.COMPLETED) }, displayId)
    }

    open fun clickWithOutcome(x: Int, y: Int, callback: (GestureOutcome) -> Unit, displayId: Int = Display.DEFAULT_DISPLAY) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        dispatchOutcome(listOf(GestureDescription.StrokeDescription(path, 0, 50)), "click at ($x, $y)", callback, displayId)
    }

    /**
     * Perform a long click gesture at the specified coordinates.
     * @param x X coordinate in pixels
     * @param y Y coordinate in pixels
     * @param durationMs Duration of the press in milliseconds
     * @param callback Result callback
     */
    fun longClick(x: Int, y: Int, durationMs: Long = 500, callback: ((Boolean) -> Unit)? = null, displayId: Int = Display.DEFAULT_DISPLAY) {
        longClickWithOutcome(x, y, durationMs, { callback?.invoke(it == GestureOutcome.COMPLETED) }, displayId)
    }

    open fun longClickWithOutcome(x: Int, y: Int, durationMs: Long, callback: (GestureOutcome) -> Unit, displayId: Int = Display.DEFAULT_DISPLAY) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        dispatchOutcome(listOf(GestureDescription.StrokeDescription(path, 0, durationMs)), "longClick at ($x, $y)", callback, displayId)
    }

    /**
     * Perform a swipe gesture from start to end coordinates.
     * @param startX Start X coordinate in pixels
     * @param startY Start Y coordinate in pixels
     * @param endX End X coordinate in pixels
     * @param endY End Y coordinate in pixels
     * @param durationMs Duration of the swipe in milliseconds
     * @param callback Result callback
     */
    fun swipe(
        startX: Int, startY: Int,
        endX: Int, endY: Int,
        durationMs: Long = 300,
        callback: ((Boolean) -> Unit)? = null,
        displayId: Int = Display.DEFAULT_DISPLAY
    ) {
        swipeWithOutcome(startX, startY, endX, endY, durationMs, { outcome ->
            callback?.invoke(outcome == GestureOutcome.COMPLETED)
        }, displayId)
    }

    open fun swipeWithOutcome(
        startX: Int, startY: Int,
        endX: Int, endY: Int,
        durationMs: Long,
        callback: (GestureOutcome) -> Unit,
        displayId: Int = Display.DEFAULT_DISPLAY
    ) {
        val path = Path().apply {
            moveTo(startX.toFloat(), startY.toFloat())
            lineTo(endX.toFloat(), endY.toFloat())
        }
        dispatchOutcome(listOf(GestureDescription.StrokeDescription(path, 0, durationMs)), "swipe ($startX,$startY)->($endX,$endY)", callback, displayId)
    }

    /** Perform one continuous gesture through all supplied points. */
    fun gesture(
        points: List<PointF>,
        durationMs: Long = 500,
        callback: ((Boolean) -> Unit)? = null,
        displayId: Int = Display.DEFAULT_DISPLAY
    ) {
        gestureWithOutcome(points, durationMs, { callback?.invoke(it == GestureOutcome.COMPLETED) }, displayId)
    }

    fun gestureWithOutcome(points: List<PointF>, durationMs: Long, callback: (GestureOutcome) -> Unit, displayId: Int = Display.DEFAULT_DISPLAY) {
        if (points.size < 2) {
            callback(GestureOutcome.REJECTED)
            return
        }
        val path = Path().apply {
            moveTo(points.first().x, points.first().y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        dispatchOutcome(
            listOf(GestureDescription.StrokeDescription(path, 0, durationMs)),
            "gesture with ${points.size} points",
            callback,
            displayId
        )
    }

    /** Continue one pointer through each segment with the same duration. */
    fun segmentedGestureWithOutcome(
        points: List<PointF>, segmentMs: Long, shouldContinue: () -> Boolean,
        callback: (GestureOutcome) -> Unit, displayId: Int = Display.DEFAULT_DISPLAY
    ) {
        if (points.size < 2 || segmentMs <= 0) { callback(GestureOutcome.REJECTED); return }
        fun path(from: PointF, to: PointF) = Path().apply { moveTo(from.x, from.y); lineTo(to.x, to.y) }
        fun next(index: Int, stroke: GestureDescription.StrokeDescription) {
            dispatchOutcome(listOf(stroke), "segmented gesture", { result ->
                if (result != GestureOutcome.COMPLETED) {
                    callback(if (index == 0) result else GestureOutcome.INTERRUPTED)
                } else if (index == points.lastIndex - 1) {
                    callback(GestureOutcome.COMPLETED)
                } else if (!shouldContinue()) {
                    // End an already held pointer before releasing the action lease.
                    val end = points[index + 1]
                    runCatching {
                        val release = stroke.continueStroke(path(end, end), 0, 1, false)
                        dispatchOutcome(listOf(release), "cancel segmented gesture", { callback(GestureOutcome.INTERRUPTED) }, displayId)
                    }.onFailure { callback(GestureOutcome.INTERRUPTED) }
                } else {
                    runCatching {
                        val continued = stroke.continueStroke(path(points[index + 1], points[index + 2]), 0, segmentMs,
                            index + 1 < points.lastIndex - 1)
                        next(index + 1, continued)
                    }.onFailure { callback(GestureOutcome.INTERRUPTED) }
                }
            }, displayId)
        }
        val first = GestureDescription.StrokeDescription(path(points[0], points[1]), 0, segmentMs, points.size > 2)
        next(0, first)
    }

    /** Perform a simultaneous two-finger pinch. Radius growth means pinch-out. */
    fun pinch(
        strokes: PhoneActionSupport.PinchStrokes,
        durationMs: Long = 500,
        callback: ((Boolean) -> Unit)? = null,
        displayId: Int = Display.DEFAULT_DISPLAY
    ) {
        val first = Path().apply {
            moveTo(strokes.firstStart.x.toFloat(), strokes.firstStart.y.toFloat())
            lineTo(strokes.firstEnd.x.toFloat(), strokes.firstEnd.y.toFloat())
        }
        val second = Path().apply {
            moveTo(strokes.secondStart.x.toFloat(), strokes.secondStart.y.toFloat())
            lineTo(strokes.secondEnd.x.toFloat(), strokes.secondEnd.y.toFloat())
        }
        dispatch(
            listOf(
                GestureDescription.StrokeDescription(first, 0, durationMs),
                GestureDescription.StrokeDescription(second, 0, durationMs)
            ),
            "pinch",
            callback,
            displayId
        )
    }

    private fun dispatch(
        strokes: List<GestureDescription.StrokeDescription>,
        description: String,
        callback: ((Boolean) -> Unit)?,
        displayId: Int
    ) {
        dispatchOutcome(strokes, description, { callback?.invoke(it == GestureOutcome.COMPLETED) }, displayId)
    }

    private fun dispatchOutcome(
        strokes: List<GestureDescription.StrokeDescription>,
        description: String,
        callback: (GestureOutcome) -> Unit,
        displayId: Int
    ) {
        val service = AccessibilityCoreService.instance ?: run {
            callback(GestureOutcome.REJECTED)
            return
        }
        if (displayId < 0 || (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < Build.VERSION_CODES.R)) {
            callback(GestureOutcome.REJECTED)
            return
        }
        val builder = GestureDescription.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setDisplayId(displayId)
        strokes.forEach(builder::addStroke)
        val accepted = service.performGesture(builder.build(), object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "$description completed")
                callback(GestureOutcome.COMPLETED)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "$description cancelled")
                callback(GestureOutcome.INTERRUPTED)
            }
        }, handler)
        if (!accepted) callback(GestureOutcome.REJECTED)
    }

    /**
     * Input text into the currently focused input field via clipboard paste.
     * Sets the text to the system clipboard, then performs ACTION_PASTE on the focused node.
     *
     * @param text The text to input
     * @param callback Result callback: true if paste succeeded
     */
    fun inputText(text: String, callback: ((Boolean) -> Unit)? = null, displayId: Int = Display.DEFAULT_DISPLAY) {
        val service = AccessibilityCoreService.instance ?: run {
            callback?.invoke(false)
            return
        }
        val root = service.getActiveWindowRoot(displayId)
        if (root == null) {
            callback?.invoke(false)
            return
        }
        try {
            val focusNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focusNode != null) {
                val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("qwenpaw_automation", text))
                val result = focusNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                Log.d(TAG, "inputText paste result: $result")
                focusNode.recycle()
                callback?.invoke(result)
            } else {
                Log.w(TAG, "inputText: no focused input node found")
                callback?.invoke(false)
            }
        } finally {
            root.recycle()
        }
    }
}
