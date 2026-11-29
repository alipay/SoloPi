package com.alipay.pi.service.accessibility

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.alipay.pi.R
import com.alipay.pi.testing.TestOperationGate

/** Main-thread-only, token-bound replay controls. */
internal class ReplayControlOverlay(
    private val service: AccessibilityCoreService,
    private val gate: TestOperationGate
) {
    private val manager = service.getSystemService(WindowManager::class.java)
    private var root: LinearLayout? = null
    private var token: String? = null
    private var dialog: AlertDialog? = null

    fun show(executionToken: String, targetPackage: String?) {
        hide()
        if (gate.activeReplayControls()?.token != executionToken) return
        val density = service.resources.displayMetrics.density
        val panel = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = (280 * density).toInt()
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = 2 * density
                setStroke(maxOf(1, density.toInt()), Color.LTGRAY)
            }
        }
        val header = LinearLayout(service).apply { orientation = LinearLayout.HORIZONTAL }
        val drag = TextView(service).apply {
            val icon = requireNotNull(service.getDrawable(R.drawable.solopi_running)).mutate()
            icon.setBounds(0, 0, (32 * density).toInt(), (32 * density).toInt())
            setCompoundDrawables(icon, null, null, null)
            textSize = 16f
            setTextColor(Color.rgb(33, 150, 243))
            gravity = Gravity.CENTER
            minimumWidth = (48 * density).toInt()
            minimumHeight = (48 * density).toInt()
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            contentDescription = service.getString(R.string.record_overlay_drag)
        }
        val body = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            addView(View(service).apply { setBackgroundColor(Color.LTGRAY) }, LinearLayout.LayoutParams(-1, 1))
            val label = targetPackage?.let { pkg ->
                runCatching { service.packageManager.getApplicationLabel(service.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            } ?: service.getString(R.string.replay_notification_title)
            addView(LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(service).apply { setText(R.string.legacy_overlay_target_caption); setTextColor(Color.DKGRAY); textSize = 14f; gravity = Gravity.CENTER }, LinearLayout.LayoutParams((60 * density).toInt(), -2))
                addView(TextView(service).apply { text = label; setTextColor(Color.rgb(255, 64, 129)); textSize = 14f; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
            })
        }
        val stop = Button(service).apply {
            contentDescription = service.getString(R.string.test_case_cancel_run)
            val icon = requireNotNull(service.getDrawable(R.drawable.solopi_close_icon)).mutate()
            icon.setBounds(0, 0, (18 * density).toInt(), (18 * density).toInt())
            setCompoundDrawables(icon, null, null, null)
            setOnClickListener { gate.cancelExecution(executionToken) }
        }
        val home = Button(service).apply {
            contentDescription = service.getString(R.string.automation_overlay_open_app)
            val icon = requireNotNull(service.getDrawable(R.drawable.solopi_home_icon)).mutate()
            icon.setTint(Color.rgb(255, 211, 34))
            icon.setBounds(0, 0, (20 * density).toInt(), (20 * density).toInt())
            setCompoundDrawables(icon, null, null, null)
            setOnClickListener {
                service.startActivity(android.content.Intent(service, com.alipay.pi.ui.MainActivity::class.java)
                    .putExtra("nav_tab", "record")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }
        }
        header.addView(drag)
        header.addView(View(service), LinearLayout.LayoutParams(0, 1, 1f))
        header.addView(home)
        header.addView(stop)
        for (button in listOf(home, stop)) {
            button.minWidth = 0
            button.minimumWidth = 0
            button.background = null
            button.setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            button.layoutParams = LinearLayout.LayoutParams((48 * density).toInt(), (48 * density).toInt())
        }
        panel.addView(header)
        panel.addView(body)
        val cardBackground = panel.background
        val params = WindowManager.LayoutParams(
            minOf(service.resources.displayMetrics.widthPixels, (280 * density).toInt()), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (service.resources.displayMetrics.widthPixels - (48 * density).toInt()).coerceAtLeast(0)
            y = (service.resources.displayMetrics.heightPixels / 2 - (24 * density).toInt()).coerceAtLeast(0)
        }
        var collapsed = false
        drag.contentDescription = service.getString(R.string.test_case_cancel_run)
        fun setCollapsed(value: Boolean) {
            collapsed = value
            drag.alpha = if (collapsed) 0.5f else 1f
            drag.compoundDrawables[0]?.let { icon ->
                val size = ((if (collapsed) 28 else 32) * density).toInt()
                icon.setBounds(0, 0, size, size)
                drag.setCompoundDrawables(icon, null, null, null)
            }
            stop.visibility = if (collapsed) View.GONE else View.VISIBLE
            home.visibility = if (collapsed) View.GONE else View.VISIBLE
            body.visibility = if (collapsed) View.GONE else View.VISIBLE
            panel.minimumWidth = if (collapsed) 0 else (280 * density).toInt()
            panel.background = if (collapsed) null else cardBackground
            params.width = if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else minOf(service.resources.displayMetrics.widthPixels, (280 * density).toInt())
            val expectedWidth = if (collapsed) (48 * density).toInt() else params.width
            params.x = params.x.coerceIn(0, (service.resources.displayMetrics.widthPixels - expectedWidth).coerceAtLeast(0))
            runCatching { manager.updateViewLayout(panel, params) }
            panel.post {
                if (root === panel && token == executionToken) {
                    params.y = params.y.coerceIn(0, (service.resources.displayMetrics.heightPixels - panel.height).coerceAtLeast(0))
                    runCatching { manager.updateViewLayout(panel, params) }
                }
            }
        }
        drag.setOnClickListener {
            if (collapsed) showStopMenu(executionToken) else setCollapsed(true)
        }
        var downX = 0f
        var downY = 0f
        var initialX = 0
        var initialY = 0
        var dragging = false
        drag.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = event.rawX; downY = event.rawY; initialX = params.x; initialY = params.y; dragging = false; true }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.rawX - downX) > ViewConfiguration.get(service).scaledTouchSlop ||
                        kotlin.math.abs(event.rawY - downY) > ViewConfiguration.get(service).scaledTouchSlop) {
                        dragging = true
                        val metrics = service.resources.displayMetrics
                        params.x = (initialX + (event.rawX - downX).toInt()).coerceIn(0, (metrics.widthPixels - panel.width).coerceAtLeast(0))
                        params.y = (initialY + (event.rawY - downY).toInt()).coerceIn(0, (metrics.heightPixels - panel.height).coerceAtLeast(0))
                        runCatching { manager.updateViewLayout(panel, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> { if (!dragging) drag.performClick(); true }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        try {
            manager.addView(panel, params)
            root = panel
            token = executionToken
            setCollapsed(true)
        } catch (_: RuntimeException) {
            root = null
            token = null
        }
    }

    private fun showStopMenu(executionToken: String) {
        if (token != executionToken || gate.currentExecutionToken() != executionToken || dialog != null) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val density = service.resources.displayMetrics.density
        val actions = object : ArrayAdapter<String>(context, android.R.layout.simple_list_item_1,
            listOf(service.getString(R.string.test_case_cancel_run))) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getView(position, convertView, parent) as TextView).apply {
                    textSize = 18f
                    setTextColor(Color.rgb(33, 33, 33))
                    setPadding((8 * density).toInt(), (16 * density).toInt(), (8 * density).toInt(), (16 * density).toInt())
                    val icon = requireNotNull(context.getDrawable(R.drawable.dialog_action_drawable_cancel)).mutate()
                    icon.setBounds(0, 0, (24 * density).toInt(), (24 * density).toInt())
                    setCompoundDrawables(icon, null, null, null)
                    compoundDrawablePadding = (8 * density).toInt()
                }
            }
        }
        val current = AlertDialog.Builder(context)
            .setTitle(R.string.automation_replay_select_action)
            .setAdapter(actions) { _, _ ->
                if (token == executionToken) gate.cancelExecution(executionToken)
            }
            .setNegativeButton(R.string.common_cancel) { _, _ -> }.create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { if (dialog === current) dialog = null }
        try {
            dialog = current
            current.show()
            current.listView.dividerHeight = 0
            current.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            current.window?.setBackgroundDrawable(GradientDrawable().apply {
                setColor(Color.WHITE)
                setStroke(1, Color.LTGRAY)
                cornerRadius = 2 * density
            })
            current.window?.setLayout(minOf(service.resources.displayMetrics.widthPixels, (225 * density).toInt()), WindowManager.LayoutParams.WRAP_CONTENT)
        } catch (_: RuntimeException) { dialog = null }
    }

    fun hide(executionToken: String? = null) {
        if (executionToken != null && token != executionToken) return
        dialog?.dismiss()
        dialog = null
        root?.let { runCatching { manager.removeViewImmediate(it) } }
        root = null
        token = null
    }
}
