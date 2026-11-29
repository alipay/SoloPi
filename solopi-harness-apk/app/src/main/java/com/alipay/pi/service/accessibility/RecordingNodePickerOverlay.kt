package com.alipay.pi.service.accessibility

import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import com.alipay.pi.R
import com.alipay.pi.testing.RecordingNodeSelectionPolicy
import kotlin.math.abs

/** One-shot overlay that selects a node without forwarding the touch to the target app. */
internal class RecordingNodePickerOverlay(private val service: AccessibilityCoreService) {
    data class Pick(val snapshot: RecordingNodeTreeSnapshot.Snapshot, val selection: RecordingNodeSelectionPolicy.Selection, val x: Int, val y: Int, val onlyScrollable: Boolean = false)

    private val manager = service.getSystemService(WindowManager::class.java)
    private var view: View? = null

    fun show(targetPackage: String, scrollable: Boolean = false, allowScrollableFallback: Boolean = false, onSelected: (Pick) -> Unit, onCancelled: () -> Unit): Boolean {
        if (view != null || targetPackage.isBlank()) return false
        val root = FrameLayout(service).apply { setBackgroundColor(Color.argb(24, 0, 0, 0)) }
        val cancel = Button(service).apply {
            setText(R.string.record_picker_cancel)
            setOnClickListener { if (dismiss()) onCancelled() }
        }
        val margin = (16 * service.resources.displayMetrics.density).toInt()
        root.addView(cancel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(margin, margin, margin, margin) })
        var downX = 0f
        var downY = 0f
        var validTouch = false
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = event.rawX; downY = event.rawY; validTouch = true }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> validTouch = false
                MotionEvent.ACTION_MOVE -> if (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop) validTouch = false
                MotionEvent.ACTION_UP -> {
                    if (validTouch && abs(event.rawX - downX) <= slop && abs(event.rawY - downY) <= slop) {
                        val snapshot = RecordingNodeTreeSnapshot.captureActive(service, targetPackage)
                        val selected = snapshot?.let {
                            when {
                                scrollable -> RecordingNodeSelectionPolicy.selectScrollable(it.nodes, event.rawX.toInt(), event.rawY.toInt())?.let { result -> RecordingNodeSelectionPolicy.MenuSelection(result, true) }
                                allowScrollableFallback -> RecordingNodeSelectionPolicy.selectForMenu(it.nodes, event.rawX.toInt(), event.rawY.toInt())
                                else -> RecordingNodeSelectionPolicy.select(it.nodes, event.rawX.toInt(), event.rawY.toInt())?.let { result -> RecordingNodeSelectionPolicy.MenuSelection(result, false) }
                            }
                        }
                        val chosen = selected?.selection
                        if (snapshot == null || chosen == null) {
                            Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_SHORT).show()
                        } else if (dismiss()) onSelected(Pick(snapshot, chosen, event.rawX.toInt(), event.rawY.toInt(), selected.onlyScrollable))
                    }
                    validTouch = false
                }
            }
            true
        }
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        return try {
            manager.addView(root, params)
            view = root
            Toast.makeText(service, R.string.record_picker_hint, Toast.LENGTH_LONG).show()
            true
        } catch (_: Exception) { false }
    }

    fun dismiss(): Boolean {
        val current = view ?: return false
        return runCatching {
            manager.removeView(current)
            view = null
            true
        }.getOrDefault(false)
    }
}
