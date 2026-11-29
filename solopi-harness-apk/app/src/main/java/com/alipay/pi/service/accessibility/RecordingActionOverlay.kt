package com.alipay.pi.service.accessibility

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.WindowManager
import android.view.View
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import android.widget.FrameLayout
import android.widget.TextView
import com.alipay.pi.R
import com.alipay.pi.testing.DirectRecordingCoordinator
import com.alipay.pi.testing.RecordingAssertionStepFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job

/** Session-bound recording controls. All window work is confined to the main thread. */
internal class RecordingActionOverlay(
    private val service: AccessibilityCoreService,
    private val recording: DirectRecordingCoordinator,
    private val skillRegistry: dagger.Lazy<com.alipay.pi.skill.SkillRegistry>
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager = service.getSystemService(WindowManager::class.java)
    private val picker = RecordingNodePickerOverlay(service)
    private val nodeHighlight = RecordingNodeHighlightOverlay(service)
    private var controls: LinearLayout? = null
    private var touchBlocker: View? = null
    private var nodeButton: Button? = null
    private var globalButton: Button? = null
    private var pauseButton: Button? = null
    private var activeId: String? = null
    private var manualId: String? = null
    private var manualDispatchingId: String? = null
    private var dialog: AlertDialog? = null
    private var attemptedId: String? = null
    private var windowRecheck: Job? = null
    private var foregroundPackage: () -> String? = {
        val root = service.rootInActiveWindow
        try { root?.packageName?.toString() } finally { @Suppress("DEPRECATION") root?.recycle() }
    }

    fun start() {
        scope.launch {
            recording.state.collectLatest { state ->
                val id = state.recordingId.takeIf { state.isRecording }
                val target = state.targetPackage
                if (id == null || target.isNullOrBlank() || !state.floatingControlsEnabled) {
                    clear()
                    attemptedId = null
                } else if (state.floatingControlsEnabled && id != activeId && id != attemptedId) {
                    clear()
                    attemptedId = id
                    show(id, target)
                }
                pauseButton?.apply {
                    contentDescription = service.getString(if (state.isPaused) R.string.record_overlay_resume else R.string.record_overlay_pause)
                    val icon = requireNotNull(service.getDrawable(if (state.isPaused) R.drawable.solopi_start_icon else R.drawable.solopi_recording_icon)).mutate()
                    val size = (22 * service.resources.displayMetrics.density).toInt()
                    icon.setBounds(0, 0, size, size)
                    setCompoundDrawables(icon, null, null, null)
                }
                nodeButton?.isEnabled = !state.isPaused
                globalButton?.isEnabled = !state.isPaused
                updateTouchBlocker()
                scheduleWindowRecheck()
            }
        }
    }

    private fun show(id: String, target: String) {
        val density = service.resources.displayMetrics.density
        val blocker = FrameLayout(service).apply { setBackgroundColor(Color.TRANSPARENT); visibility = View.GONE }
        var singleTouch = false
        var touchDownX = 0f
        var touchDownY = 0f
        var downTime = 0L
        var moved = false
        val touchSlop = ViewConfiguration.get(service).scaledTouchSlop
        blocker.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    singleTouch = manualId == null && recording.beginManualAction(id)
                    if (singleTouch) manualId = id
                    touchDownX = event.rawX
                    touchDownY = event.rawY
                    downTime = event.eventTime
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(event.rawX - touchDownX) > touchSlop || kotlin.math.abs(event.rawY - touchDownY) > touchSlop) moved = true
                MotionEvent.ACTION_POINTER_DOWN -> singleTouch = false
                MotionEvent.ACTION_CANCEL -> {
                    singleTouch = false
                    if (manualId == id) finishManual(id)
                }
                MotionEvent.ACTION_UP -> {
                    if (singleTouch && manualId == id) {
                        blocker.visibility = View.GONE
                        controls?.visibility = View.INVISIBLE
                        val snapshot = RecordingNodeTreeSnapshot.captureActive(service, target)
                        if (snapshot != null && moved) {
                            val step = com.alipay.pi.data.model.TestStep(toolName = "phone_swipe", arguments = mapOf(
                                "start_x" to touchDownX.toInt(), "start_y" to touchDownY.toInt(),
                                "end_x" to event.rawX.toInt(), "end_y" to event.rawY.toInt(),
                                "duration_ms" to (event.eventTime - downTime).coerceIn(50L, 30_000L)))
                            scope.launch {
                                delay(300)
                                executeStep(id, step) {
                                    recording.state.value.isRecording && recording.state.value.recordingId == id &&
                                        RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == snapshot.windowId
                                }
                            }
                        } else {
                            val selected = snapshot?.let { com.alipay.pi.testing.RecordingNodeSelectionPolicy.selectForMenu(it.nodes, event.rawX.toInt(), event.rawY.toInt()) }
                            if (snapshot != null && selected != null) {
                                choosePickedNodeAction(id, target, RecordingNodePickerOverlay.Pick(snapshot, selected.selection, event.rawX.toInt(), event.rawY.toInt(), selected.onlyScrollable))
                            } else {
                                finishManual(id)
                                Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else if (manualId == id) finishManual(id)
                    singleTouch = false
                }
            }
            true
        }
        val blockParams = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            manager.addView(blocker, blockParams)
            touchBlocker = blocker
        } catch (_: Exception) {
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_LONG).show()
            scope.launch { recording.stopAndAwait(id) }
            return
        }
        val root = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = (280 * density).toInt()
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = 2f * density
                setStroke(maxOf(1, density.toInt()), Color.LTGRAY)
            }
        }
        val header = LinearLayout(service).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val details = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }
        val actionRow = LinearLayout(service).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val dragHandle = TextView(service).apply {
            val icon = requireNotNull(service.getDrawable(R.drawable.solopi_float)).mutate()
            icon.setBounds(0, 0, (32 * density).toInt(), (32 * density).toInt())
            setCompoundDrawables(icon, null, null, null)
            textSize = 20f
            contentDescription = service.getString(R.string.record_overlay_drag)
            gravity = Gravity.CENTER
            minimumWidth = (48 * density).toInt()
            minimumHeight = (48 * density).toInt()
            val padding = (8 * density).toInt()
            setPadding(padding, 0, padding, 0)
        }
        header.addView(dragHandle)
        header.addView(View(service), LinearLayout.LayoutParams(0, 1, 1f))
        fun guardedButton(button: Button, action: () -> Unit) {
            var armed = false
            var multiTouch = false
            button.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        multiTouch = false
                        armed = false
                        if (!recording.state.value.isPaused) {
                            if (manualId != null || !recording.beginManualAction(id)) return@setOnTouchListener true
                            manualId = id
                            armed = true
                        }
                        view.isPressed = true
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> { multiTouch = true; view.isPressed = false }
                    MotionEvent.ACTION_MOVE -> {
                        val margin = ViewConfiguration.get(service).scaledTouchSlop
                        view.isPressed = !multiTouch && event.x >= -margin && event.y >= -margin &&
                            event.x < view.width + margin && event.y < view.height + margin
                    }
                    MotionEvent.ACTION_UP -> {
                        val margin = ViewConfiguration.get(service).scaledTouchSlop
                        val click = view.isPressed && !multiTouch && event.x >= -margin && event.y >= -margin &&
                            event.x < view.width + margin && event.y < view.height + margin
                        view.isPressed = false
                        if (click) view.performClick() else if (armed && manualId == id) finishManual(id)
                        armed = false
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        view.isPressed = false
                        if (armed && manualId == id) finishManual(id)
                        armed = false
                    }
                }
                true
            }
            button.setOnClickListener { action() }
        }
        nodeButton = Button(service).apply {
            setText(R.string.record_overlay_node_action)
            guardedButton(this) { chooseNodeAction(id, target) }
        }.also(actionRow::addView)
        globalButton = Button(service).apply {
            setText(R.string.record_overlay_global_action)
            guardedButton(this) { chooseGlobalAction(id, target) }
        }.also(actionRow::addView)
        pauseButton = Button(service).apply {
            contentDescription = service.getString(R.string.record_overlay_pause)
            guardedButton(this) {
                if (recording.state.value.isPaused) {
                    if (RecordingNodeTreeSnapshot.captureActive(service, target) == null) {
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else recording.resumeRecording(id)
                } else {
                    val isolated = manualId == id
                    if (recording.pauseRecording(id, isolated)) {
                        if (isolated) manualId = null
                        Toast.makeText(service, R.string.record_overlay_paused_notice, Toast.LENGTH_LONG).show()
                    } else if (isolated) finishManual(id)
                }
            }
        }.also(header::addView)
        header.addView(Button(service).apply {
            contentDescription = service.getString(R.string.automation_overlay_open_app)
            val icon = requireNotNull(service.getDrawable(R.drawable.solopi_home_icon)).mutate()
            icon.setTint(Color.rgb(255, 211, 34))
            icon.setBounds(0, 0, (20 * density).toInt(), (20 * density).toInt())
            setCompoundDrawables(icon, null, null, null)
            guardedButton(this) {
                try {
                    service.startActivity(android.content.Intent(service, com.alipay.pi.ui.MainActivity::class.java)
                        .putExtra("nav_tab", "record")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
                } finally {
                    if (manualId == id) finishManual(id)
                }
            }
        })
        header.addView(Button(service).apply {
            contentDescription = service.getString(R.string.record_stop)
            val icon = requireNotNull(service.getDrawable(R.drawable.solopi_close_icon)).mutate()
            icon.setBounds(0, 0, (18 * density).toInt(), (18 * density).toInt())
            setCompoundDrawables(icon, null, null, null)
            guardedButton(this) {
                stopRecording(id)
            }
        })
        val targetName = runCatching { service.packageManager.getApplicationLabel(service.packageManager.getApplicationInfo(target, 0)).toString() }.getOrDefault(target)
        details.addView(View(service).apply { setBackgroundColor(Color.LTGRAY) }, LinearLayout.LayoutParams(-1, 1))
        details.addView(LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(TextView(service).apply { setText(R.string.legacy_overlay_target_caption); setTextColor(Color.DKGRAY); textSize = 14f; gravity = Gravity.CENTER }, LinearLayout.LayoutParams((60 * density).toInt(), -2))
            addView(TextView(service).apply { text = targetName; setTextColor(Color.rgb(255, 64, 129)); textSize = 14f; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        details.addView(actionRow)
        root.addView(header)
        root.addView(details)
        val cardBackground = root.background
        var collapsed = false
        dragHandle.contentDescription = service.getString(R.string.record_overlay_menu_icon)
        fun setCollapsed(value: Boolean) {
            collapsed = value
            dragHandle.alpha = if (collapsed) 0.5f else 1f
            dragHandle.compoundDrawables[0]?.let { icon ->
                val size = ((if (collapsed) 28 else 32) * density).toInt()
                icon.setBounds(0, 0, size, size)
                dragHandle.setCompoundDrawables(icon, null, null, null)
            }
            for (index in 1 until header.childCount) header.getChildAt(index).visibility = if (collapsed) View.GONE else View.VISIBLE
            details.visibility = if (collapsed) View.GONE else View.VISIBLE
            root.minimumWidth = if (collapsed) 0 else (280 * density).toInt()
            root.background = if (collapsed) null else cardBackground
            root.post {
                val layout = root.layoutParams as? WindowManager.LayoutParams ?: return@post
                val metrics = service.resources.displayMetrics
                layout.width = if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else minOf(metrics.widthPixels, (280 * density).toInt())
                val expectedWidth = if (collapsed) (48 * density).toInt() else layout.width
                layout.x = layout.x.coerceIn(0, (metrics.widthPixels - expectedWidth).coerceAtLeast(0))
                layout.y = layout.y.coerceIn(0, (metrics.heightPixels - root.height).coerceAtLeast(0))
                runCatching { manager.updateViewLayout(root, layout) }
            }
        }
        dragHandle.setOnClickListener {
            if (recording.state.value.isPaused) {
                if (RecordingNodeTreeSnapshot.captureActive(service, target) == null) {
                    showSessionControls(id, paused = true)
                } else recording.resumeRecording(id)
            } else if (collapsed) {
                chooseGlobalAction(id, target)
            } else {
                setCollapsed(true)
            }
        }
        for (container in listOf(header, actionRow)) for (index in 0 until container.childCount) {
            (container.getChildAt(index) as? Button)?.apply {
                setAllCaps(false)
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setSingleLine(true)
                if (container === header) background = null
                val horizontal = (6 * density).toInt()
                setPadding(horizontal, 0, horizontal, 0)
            }
        }
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (service.resources.displayMetrics.widthPixels - (48 * density).toInt()).coerceAtLeast(0)
            y = (service.resources.displayMetrics.heightPixels / 2 - (24 * density).toInt()).coerceAtLeast(0)
        }
        setCollapsed(true)
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var dragging = false
        var dragStartedWhilePaused = false
        val slop = ViewConfiguration.get(service).scaledTouchSlop
        dragHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (manualId != null) return@setOnTouchListener false
                    val current = recording.state.value
                    dragStartedWhilePaused = current.isRecording && current.recordingId == id && current.isPaused
                    if (!dragStartedWhilePaused) {
                        if (!recording.beginManualAction(id)) return@setOnTouchListener false
                        manualId = id
                    }
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y; dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) dragging = true
                    if (dragging) {
                        val metrics = service.resources.displayMetrics
                        params.x = (startX + dx.toInt()).coerceIn(0, (metrics.widthPixels - root.width).coerceAtLeast(0))
                        params.y = (startY + dy.toInt()).coerceIn(0, (metrics.heightPixels - root.height).coerceAtLeast(0))
                        runCatching { manager.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP && !dragging) dragHandle.performClick()
                    if (!dragStartedWhilePaused && dialog == null) finishManual(id)
                    dragStartedWhilePaused = false
                    true
                }
                else -> true
            }
        }
        try {
            manager.addView(root, params)
            controls = root
            activeId = id
        } catch (_: Exception) {
            touchBlocker?.let { runCatching { manager.removeView(it) } }
            touchBlocker = null
            scope.launch { recording.stopAndAwait(id) }
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecording(id: String) {
        if (manualId == null && recording.beginManualAction(id)) manualId = id
        scope.launch {
            recording.stopAndAwait(id)
            val stopped = recording.state.value
            if (!stopped.isRecording && stopped.recordingId == id) {
                try {
                    service.startActivity(android.content.Intent(service, com.alipay.pi.ui.MainActivity::class.java)
                        .putExtra("nav_tab", "record")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
                } catch (_: RuntimeException) {
                    Toast.makeText(service, R.string.record_stop_return_notice, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showSessionControls(id: String, paused: Boolean) {
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        var selected = false
        val labels = if (paused) arrayOf(service.getString(R.string.record_stop))
            else arrayOf(service.getString(R.string.record_overlay_pause), service.getString(R.string.record_stop))
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_global_action)
            .setItems(labels) { _, which ->
                selected = true
                if (!paused && which == 0) {
                    if (recording.pauseRecording(id, alreadyIsolated = manualId == id)) {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_overlay_paused_notice, Toast.LENGTH_LONG).show()
                    } else finishManual(id)
                } else stopRecording(id)
            }
            .setNegativeButton(R.string.common_cancel) { _, _ -> }.create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener {
            if (dialog === current) dialog = null
            if (!selected) {
                if (manualId == id) finishManual(id) else restoreControls(id)
            }
        }
        try { dialog = current; current.show() } catch (_: RuntimeException) {
            dialog = null
            if (manualId == id) finishManual(id) else restoreControls(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun chooseGlobalAction(id: String, target: String) {
        if (!claimManualAction(id)) return
        controls?.visibility = View.INVISIBLE
        val original = RecordingNodeTreeSnapshot.captureActive(service, target)
        if (original == null) {
            showSessionControls(id, paused = false)
            return
        }
        val originalFocus = focusedInputPick(target)
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        var selected = false
        val labels = listOf(service.getString(R.string.record_overlay_back), service.getString(R.string.record_overlay_home),
                service.getString(R.string.record_overlay_recents), service.getString(R.string.record_overlay_notifications),
                service.getString(R.string.record_overlay_timed_wait), service.getString(R.string.record_overlay_screenshot),
                service.getString(R.string.record_overlay_set_variable), service.getString(R.string.record_scroll_up),
                service.getString(R.string.record_scroll_down), service.getString(R.string.record_scroll_left), service.getString(R.string.record_scroll_right),
                service.getString(R.string.record_overlay_handle_alert), service.getString(R.string.record_pinch_in),
                service.getString(R.string.record_pinch_out), service.getString(R.string.record_overlay_assert_toast),
                service.getString(R.string.record_overlay_global_input), service.getString(R.string.record_overlay_check),
                service.getString(R.string.record_overlay_draw_gesture), service.getString(R.string.record_overlay_open_scheme),
                service.getString(R.string.record_overlay_pause), service.getString(R.string.record_stop))
        lateinit var current: AlertDialog
        val menu = RecordingActionMenu(context, listOf(
            RecordingActionMenu.Group(service.getString(R.string.record_group_device), R.drawable.dialog_action_drawable_device_operation, (listOf(0, 1, 11, 5, 4, 3, 2)).map { labels[it] to it }),
            RecordingActionMenu.Group(service.getString(R.string.record_group_app), R.drawable.dialog_action_drawable_app_operation, listOf(labels[14] to 14, labels[18] to 18)),
            RecordingActionMenu.Group(service.getString(R.string.record_group_scroll), R.drawable.dialog_action_drawable_scroll, (listOf(7, 8, 9, 10, 12, 13, 15, 17)).map { labels[it] to it }),
            RecordingActionMenu.Group(service.getString(R.string.record_group_logic), R.drawable.dialog_action_drawable_logic, listOf(labels[6] to 6, labels[16] to 16)),
            RecordingActionMenu.Group(service.getString(R.string.record_group_flow), R.drawable.dialog_action_drawable_finish, listOf(labels[20] to 20, labels[19] to 19))
        ), mapOf(
            0 to R.drawable.dialog_action_drawable_back, 1 to R.drawable.dialog_action_drawable_home,
            2 to R.drawable.dialog_action_drawable_tasks, 3 to R.drawable.dialog_action_drawable_notification,
            4 to R.drawable.dialog_action_drawable_sleep, 5 to R.drawable.dialog_action_drawable_screenshot,
            6 to R.drawable.dialog_action_drawable_variable, 7 to R.drawable.dialog_action_drawable_scroll_up,
            8 to R.drawable.dialog_action_drawable_scroll_down, 9 to R.drawable.dialog_action_drawable_scroll_left,
            10 to R.drawable.dialog_action_drawable_scroll_right, 11 to R.drawable.dialog_action_drawable_handle_alert,
            12 to R.drawable.dialog_action_drawable_pinch_in, 13 to R.drawable.dialog_action_drawable_pinch_out,
            14 to R.drawable.dialog_action_drawable_assert, 15 to R.drawable.dialog_action_drawable_input,
            16 to R.drawable.dialog_action_drawable_check, 17 to R.drawable.dialog_action_drawable_gesture,
            18 to R.drawable.dialog_action_drawable_scheme, 19 to R.drawable.dialog_action_drawable_cancel,
            20 to R.drawable.dialog_action_drawable_finish
        )) { which ->
                selected = true
                current.dismiss()
                if (which == 19) {
                    if (recording.pauseRecording(id, alreadyIsolated = manualId == id)) {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_overlay_paused_notice, Toast.LENGTH_LONG).show()
                    } else finishManual(id)
                    return@RecordingActionMenu
                }
                if (which == 20) {
                    stopRecording(id)
                    return@RecordingActionMenu
                }
                if (which == 18) {
                    scope.launch { delay(300); configureScheme(id, target, original.windowId) }
                    return@RecordingActionMenu
                }
                if (which == 17) {
                    scope.launch { delay(300); configureGlobalGesture(id, target, original.windowId) }
                    return@RecordingActionMenu
                }
                if (which == 16) {
                    scope.launch { delay(300); configureCheck(id, target, original.windowId) }
                    return@RecordingActionMenu
                }
                if (which == 15) {
                    if (originalFocus == null || originalFocus.snapshot.windowId != original.windowId) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else scope.launch { delay(300); configureInput(id, target, originalFocus, focusedOnly = true) }
                    return@RecordingActionMenu
                }
                if (which == 14) {
                    scope.launch { delay(300); configureToastAssertion(id, target, original.windowId) }
                    return@RecordingActionMenu
                }
                if (which == 4) {
                    scope.launch { delay(300); configureTimedWait(id, target, original.windowId) }
                    return@RecordingActionMenu
                }
                if (which == 5) {
                    scope.launch { delay(300); configureScreenshot(id, target, original.windowId) }
                    return@RecordingActionMenu
                }
                if (which == 6) {
                    scope.launch { delay(300); configureVariable(id, target, original.windowId) }
                    return@RecordingActionMenu
                }
                if (which in 7..10 || which in 12..13) {
                    val step = if (which in 7..10) {
                        val direction = listOf("up", "down", "left", "right")[which - 7]
                        com.alipay.pi.data.model.TestStep(toolName = "phone_scroll", arguments = mapOf("direction" to direction))
                    } else {
                        com.alipay.pi.data.model.TestStep(toolName = "phone_pinch", arguments = mapOf(
                            "legacy_pinch_direction" to if (which == 12) "in" else "out", "duration_ms" to 600))
                    }
                    scope.launch {
                        delay(300)
                        executeStep(id, step) {
                            recording.state.value.isRecording && recording.state.value.recordingId == id &&
                                RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == original.windowId
                        }
                    }
                    return@RecordingActionMenu
                }
                if (which == 11) {
                    val step = com.alipay.pi.data.model.TestStep(toolName = "phone_handle_alert", arguments = mapOf("legacy_alert" to true))
                    scope.launch {
                        delay(300)
                        executeStep(id, step) {
                            recording.state.value.isRecording && recording.state.value.recordingId == id &&
                                RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == original.windowId
                        }
                    }
                    return@RecordingActionMenu
                }
                val tool = listOf("phone_press_back", "phone_press_home", "phone_press_recents", "phone_open_notifications")[which]
                val step = com.alipay.pi.data.model.TestStep(toolName = tool)
                scope.launch {
                    delay(300)
                    executeStep(id, step) {
                        recording.state.value.isRecording && recording.state.value.recordingId == id &&
                            RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == original.windowId
                    }
                }
            }
        current = AlertDialog.Builder(context)
            .setView(menu).setNegativeButton(R.string.common_cancel) { _, _ -> }.create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener {
            if (dialog === current) dialog = null
            if (!selected) finishManual(id)
        }
        try { dialog = current; current.show(); sizeActionMenu(current) } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureToastAssertion(id: String, target: String, windowId: Int) {
        if (manualId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val modes = listOf("contains" to R.string.record_assert_mode_contains, "exact" to R.string.record_assert_mode_exact,
            "regex" to R.string.record_assert_mode_regex, "greater_than" to R.string.record_assert_mode_gt,
            "greater_or_equal" to R.string.record_assert_mode_gte, "numeric_equal" to R.string.record_assert_mode_equal,
            "less_than" to R.string.record_assert_mode_lt, "less_or_equal" to R.string.record_assert_mode_lte)
        val mode = Spinner(context).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, modes.map { service.getString(it.second) }) }
        val expected = EditText(context).apply { hint = service.getString(R.string.record_assert_expected); setSingleLine(true) }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(mode); addView(expected)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_assert_toast).setView(content)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }.setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { if (dialog === current) dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = expected.text.toString()
                val selectedMode = modes[mode.selectedItemPosition].first
                if (value.isEmpty() || value.length > 4000 || (selectedMode == "regex" && runCatching { Regex(value) }.isFailure) ||
                    (mode.selectedItemPosition >= 3 && value.toDoubleOrNull()?.isFinite() != true)) {
                    expected.error = service.getString(R.string.record_assert_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    val step = com.alipay.pi.data.model.TestStep(toolName = "phone_assert_toast", arguments = mapOf(
                        "expected" to value, "mode" to selectedMode, "package_name" to target, "timeout_ms" to 3000, "lookback_ms" to 3000))
                    if (RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId != windowId || !recording.finishManualAction(id, step)) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_assert_added, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureScheme(id: String, target: String, windowId: Int) {
        if (manualId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val address = EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            hint = service.getString(R.string.record_scheme_hint)
            setSingleLine(true)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_open_scheme)
            .setMessage(R.string.record_scheme_notice).setView(address)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }.setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { if (dialog === current) dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val uri = address.text.toString().trim()
                if (uri.length > 4096 || uri.any { it.isISOControl() } || !Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(uri)) {
                    address.error = service.getString(R.string.record_scheme_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                val step = com.alipay.pi.data.model.TestStep(toolName = "phone_open_scheme", arguments = mapOf("uri" to uri))
                scope.launch {
                    delay(300)
                    executeStep(id, step) {
                        recording.state.value.isRecording && recording.state.value.recordingId == id &&
                            RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == windowId
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun configureGlobalGesture(id: String, target: String, windowId: Int, nodePick: RecordingNodePickerOverlay.Pick? = null) {
        val display = service.getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: run { finishManual(id); return }
        val metrics = android.util.DisplayMetrics().also(display::getRealMetrics)
        val initialRotation = display.rotation
        fun validTarget() = manualId == id && recording.state.value.isRecording && recording.state.value.recordingId == id &&
            RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == windowId &&
            (nodePick == null || validatePickedNode(id, target, nodePick)) &&
            display.rotation == initialRotation && android.util.DisplayMetrics().also(display::getRealMetrics).let {
                it.widthPixels == metrics.widthPixels && it.heightPixels == metrics.heightPixels
            }
        if (!validTarget()) { finishManual(id); return }
        val screen = runCatching { service.takeScreenshotAsync() }.getOrNull() ?: run {
            val adb = com.alipay.pi.service.adb.AdbFallbackExecutor(service.adbManager, service)
            if (!adb.isLocalAvailable) null else withContext(Dispatchers.IO) {
                adb.takeScreenshot()?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
            }
        }
        if (screen == null || screen.width != metrics.widthPixels || screen.height != metrics.heightPixels || !validTarget()) {
            screen?.recycle()
            finishManual(id)
            Toast.makeText(service, R.string.record_gesture_capture_failed, Toast.LENGTH_LONG).show()
            return
        }
        val screenshot = if (nodePick == null) screen else {
            val b = nodePick.selection.node.bounds
            val cropped = runCatching {
                require(b.valid && b.right <= screen.width && b.bottom <= screen.height)
                android.graphics.Bitmap.createBitmap(screen, b.left, b.top, b.right - b.left, b.bottom - b.top)
            }.getOrNull()
            if (cropped !== screen) screen.recycle()
            if (cropped == null) {
                finishManual(id)
                Toast.makeText(service, R.string.record_gesture_capture_failed, Toast.LENGTH_LONG).show()
                return
            }
            cropped
        }
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val pad = RecordingGesturePad(context, screenshot).apply { tag = "recording_gesture_pad"; isFocusableInTouchMode = true }
        val duration = EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = service.getString(R.string.record_gesture_duration)
            setText("600")
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(duration)
            addView(pad, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (metrics.heightPixels * 0.55f).toInt()))
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_draw_gesture)
            .setMessage(R.string.record_gesture_draw_notice).setView(container)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }.setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener {
            if (dialog === current) dialog = null
            screenshot.recycle()
            if (!confirmed) finishManual(id)
        }
        try {
            dialog = current
            current.show()
            pad.requestFocus()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val points = pad.gesture()
                if (points == null) {
                    Toast.makeText(service, R.string.record_gesture_invalid, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val durationMs = duration.text.toString().toLongOrNull()
                if (durationMs == null || durationMs !in 50L..PhoneActionSupport.MAX_GESTURE_DURATION_MS) {
                    duration.error = service.getString(R.string.record_gesture_duration_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                val arguments = if (nodePick == null) mapOf("legacy_screen_points" to points, "duration_ms" to durationMs)
                    else nodePick.selection.locator + mapOf("legacy_node_points" to points, "duration_ms" to durationMs, "require_non_sensitive" to true)
                val step = com.alipay.pi.data.model.TestStep(toolName = "phone_gesture", arguments = arguments)
                scope.launch { delay(300); executeStep(id, step) { validTarget() } }
            }
        } catch (_: Exception) {
            dialog = null
            if (!screenshot.isRecycled) screenshot.recycle()
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureCheck(id: String, target: String, windowId: Int, pick: RecordingNodePickerOverlay.Pick? = null) {
        if (manualId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val expression = EditText(context).apply { hint = service.getString(if (pick == null) R.string.record_overlay_check_hint else R.string.record_overlay_node_check_hint); setSingleLine(true) }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_check)
            .setMessage(R.string.record_overlay_check_notice).setView(expression)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }.setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { if (dialog === current) dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = expression.text.toString().trim()
                val operator = listOf(">=", "<=", "==", "<>", "!=", ">", "<", "=").firstOrNull(value::contains)
                val parts = operator?.let { value.split(it, limit = 2) }
                if (value.length > 4000 || parts == null || parts.any { it.isBlank() }) {
                    expression.error = service.getString(R.string.record_overlay_check_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    if (pick != null && !validatePickedNode(id, target, pick)) {
                        finishManual(id)
                        return@launch
                    }
                    val step = com.alipay.pi.data.model.TestStep(toolName = com.alipay.pi.testing.ReplayControlFlow.CHECK,
                        arguments = mapOf("expression" to value) + (pick?.let { mapOf("locator" to it.selection.locator) } ?: emptyMap()))
                    if (RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId != windowId || !recording.finishManualAction(id, step)) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_assert_added, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureVariable(id: String, target: String, windowId: Int) {
        if (manualId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val name = EditText(context).apply { hint = service.getString(R.string.record_overlay_variable_name); setSingleLine(true) }
        val expression = EditText(context).apply { hint = service.getString(R.string.record_overlay_variable_expression) }
        val type = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                listOf(service.getString(R.string.record_overlay_variable_string), service.getString(R.string.record_overlay_variable_integer)))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(name); addView(type); addView(expression)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_set_variable)
            .setMessage(R.string.record_overlay_variable_expression_notice).setView(content)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { if (dialog === current) dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val step = com.alipay.pi.testing.RecordingVariableStepFactory.create(name.text.toString(),
                    if (type.selectedItemPosition == 0) "string" else "integer", expression.text.toString())
                if (step == null) {
                    expression.error = service.getString(R.string.record_overlay_variable_expression_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    val valid = recording.state.value.isRecording && recording.state.value.recordingId == id &&
                        RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == windowId
                    if (!valid || !recording.finishManualAction(id, step)) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_overlay_variable_added, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureScreenshot(id: String, target: String, windowId: Int) {
        if (manualId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val name = EditText(context).apply {
            setSingleLine(true)
            setText("recording_${System.currentTimeMillis()}")
            hint = service.getString(R.string.record_overlay_screenshot_name)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_screenshot)
            .setMessage(R.string.record_overlay_screenshot_notice).setView(name)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { if (dialog === current) dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = name.text.toString().trim()
                if (runCatching { com.alipay.pi.testing.LegacyScreenshotName.fileName(value) }.isFailure) {
                    name.error = service.getString(R.string.record_overlay_screenshot_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                val step = com.alipay.pi.data.model.TestStep(toolName = "phone_screenshot", arguments = mapOf("legacy_screenshot_name" to value))
                scope.launch {
                    delay(300)
                    executeStep(id, step) {
                        recording.state.value.isRecording && recording.state.value.recordingId == id &&
                            RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == windowId
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureTimedWait(id: String, target: String, windowId: Int) {
        if (manualId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val seconds = EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("1")
            hint = service.getString(R.string.record_overlay_wait_seconds)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_timed_wait)
            .setView(seconds).setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { if (dialog === current) dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = seconds.text.toString().toIntOrNull()
                if (value == null || value !in 1..30) {
                    seconds.error = service.getString(R.string.record_overlay_wait_seconds_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch { delay(300); waitAndRecord(id, target, windowId, value) }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun waitAndRecord(id: String, target: String, windowId: Int, seconds: Int) {
        if (manualId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return
        if (RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId != windowId) {
            finishManual(id)
            Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        var completed = false
        var waitJob: Job? = null
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_timed_wait)
            .setMessage(R.string.record_overlay_wait_in_progress)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }.create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener {
            if (dialog === current) dialog = null
            if (!completed) { waitJob?.cancel(); finishManual(id) }
        }
        try {
            dialog = current
            current.show()
            waitJob = scope.launch {
                delay(seconds * 1_000L)
                completed = true
                current.dismiss()
                delay(300)
                val valid = RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == windowId
                val step = com.alipay.pi.data.model.TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to seconds))
                if (!valid || !recording.finishManualAction(id, step)) {
                    finishManual(id)
                    Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                } else {
                    manualId = null
                    restoreControls(id)
                    Toast.makeText(service, R.string.record_overlay_timed_wait_added, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun chooseNodeAction(id: String, target: String) {
        if (!claimManualAction(id)) return
        controls?.visibility = View.INVISIBLE
        val shown = picker.show(target, allowScrollableFallback = true, onSelected = { pick -> choosePickedNodeAction(id, target, pick) },
            onCancelled = { finishManual(id) })
        if (!shown) {
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun choosePickedNodeAction(id: String, target: String, pick: RecordingNodePickerOverlay.Pick) {
        if (manualId != id) return
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        var selected = false
        val labels = listOf(service.getString(R.string.record_overlay_assert), service.getString(R.string.record_overlay_wait),
            service.getString(R.string.record_overlay_click), service.getString(R.string.record_overlay_long_click),
            service.getString(R.string.record_overlay_multi_click), service.getString(R.string.record_overlay_input),
            service.getString(R.string.record_overlay_scroll), service.getString(R.string.record_overlay_optional_click),
            service.getString(R.string.record_overlay_node_variable), service.getString(R.string.record_scroll_up),
            service.getString(R.string.record_scroll_down), service.getString(R.string.record_scroll_left), service.getString(R.string.record_scroll_right),
            service.getString(R.string.record_overlay_input_search), service.getString(R.string.record_overlay_click_input),
            service.getString(R.string.record_overlay_draw_gesture), service.getString(R.string.record_overlay_check))
        fun group(title: Int, icon: Int, vararg indices: Int) = RecordingActionMenu.Group(
            service.getString(title), icon, indices.map { labels[it] to it })
        val groups = if (pick.onlyScrollable) listOf(group(R.string.record_group_scroll, R.drawable.dialog_action_drawable_scroll, 9, 10, 11, 12, 15)) else listOf(
            group(R.string.record_group_click, R.drawable.dialog_action_drawable_quick_click_2, 2, 3, 7, 4, 14),
            group(R.string.record_group_input, R.drawable.dialog_action_drawable_input, 5, 13),
            group(R.string.record_group_scroll, R.drawable.dialog_action_drawable_scroll, 9, 10, 11, 12, 15),
            group(R.string.record_group_assert, R.drawable.dialog_action_drawable_assert, 0, 1, 8, 16))
        lateinit var current: AlertDialog
        val menu = RecordingActionMenu(context, groups, mapOf(
            0 to R.drawable.dialog_action_drawable_assert, 1 to R.drawable.dialog_action_drawable_sleep,
            2 to R.drawable.dialog_action_drawable_click, 3 to R.drawable.dialog_action_drawable_long_click,
            4 to R.drawable.dialog_action_drawable_multi_click, 5 to R.drawable.dialog_action_drawable_input,
            7 to R.drawable.dialog_action_drawable_click_if_exists, 8 to R.drawable.dialog_action_drawable_variable,
            9 to R.drawable.dialog_action_drawable_scroll_up, 10 to R.drawable.dialog_action_drawable_scroll_down,
            11 to R.drawable.dialog_action_drawable_scroll_left, 12 to R.drawable.dialog_action_drawable_scroll_right,
            13 to R.drawable.dialog_action_drawable_search, 14 to R.drawable.dialog_action_drawable_click,
            15 to R.drawable.dialog_action_drawable_gesture, 16 to R.drawable.dialog_action_drawable_check
        )) { which ->
                selected = true
                current.dismiss()
                if (which == 16) {
                    scope.launch { delay(300); configureCheck(id, target, pick.snapshot.windowId, pick) }
                } else if (which == 15) {
                    scope.launch { delay(300); configureGlobalGesture(id, target, pick.snapshot.windowId, pick) }
                } else if (which in 9..12) {
                    val container = com.alipay.pi.testing.RecordingNodeSelectionPolicy.selectScrollable(pick.snapshot.nodes, pick.x, pick.y)
                    if (container == null) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_SHORT).show()
                    } else executeNodeScroll(id, target, pick.copy(selection = container), listOf("up", "down", "left", "right")[which - 9])
                } else executePickedNodeAction(id, target, which, pick)
            }
        current = AlertDialog.Builder(context)
            .setView(menu).setNegativeButton(R.string.common_cancel) { _, _ -> }.create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener {
            nodeHighlight.hide()
            if (dialog === current) dialog = null
            if (!selected) finishManual(id)
        }
        try { nodeHighlight.show(pick); dialog = current; current.show(); sizeActionMenu(current) } catch (_: Exception) {
            nodeHighlight.hide()
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun sizeActionMenu(dialog: AlertDialog) {
        val metrics = service.resources.displayMetrics
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
            setColor(Color.WHITE)
            setStroke(1, Color.LTGRAY)
            cornerRadius = 2 * metrics.density
        })
        dialog.window?.setLayout(minOf(metrics.widthPixels, (260 * metrics.density).toInt()),
            minOf(metrics.heightPixels, (440 * metrics.density).toInt()))
    }

    private fun executePickedNodeAction(id: String, target: String, action: Int, pick: RecordingNodePickerOverlay.Pick) {
        if (manualId != id) return
            when (action) {
                1 -> configureWait(id, target, pick)
                2 -> executeClick(id, target, pick, "phone_click_element_at")
                3 -> executeClick(id, target, pick, "phone_long_click_element")
                4 -> configureMultiClick(id, target, pick)
                5 -> configureInput(id, target, pick)
                13 -> configureInput(id, target, pick, search = true)
                14 -> configureInput(id, target, pick, clickFirst = true)
                7 -> executeClick(id, target, pick, "phone_click_element_if_exists_at")
                8 -> configureNodeVariable(id, target, pick)
                else -> configureAssertion(id, target, pick)
            }
    }

    private fun configureNodeVariable(id: String, target: String, pick: RecordingNodePickerOverlay.Pick) {
        val selected = pick.selection.node
        val fields = listOfNotNull(
            selected.text?.let { "text" to R.string.record_assert_field_text },
            selected.description?.let { "description" to R.string.record_assert_field_description },
            selected.resourceId?.let { "resourceId" to R.string.record_assert_field_id }
        )
        if (fields.isEmpty()) { finishManual(id); return }
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val field = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, fields.map { service.getString(it.second) })
        }
        val name = EditText(context).apply { hint = service.getString(R.string.record_overlay_variable_name); setSingleLine(true) }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(field); addView(name)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_node_variable)
            .setMessage(R.string.record_overlay_variable_notice).setView(content)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val step = com.alipay.pi.testing.RecordingNodeVariableStepFactory.create(
                    pick.selection, name.text.toString(), fields[field.selectedItemPosition].first)
                if (step == null) {
                    name.error = service.getString(R.string.record_overlay_variable_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    val fresh = RecordingNodeTreeSnapshot.captureActive(service, target)
                    val currentSelection = fresh?.let { com.alipay.pi.testing.RecordingNodeSelectionPolicy.select(it.nodes, pick.x, pick.y) }
                    if (fresh?.windowId != pick.snapshot.windowId || currentSelection != pick.selection ||
                        !recording.finishManualAction(id, step)) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_overlay_variable_added, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun executeNodeScroll(id: String, target: String, pick: RecordingNodePickerOverlay.Pick, direction: String) {
        val locator = pick.selection.locator - "legacy_node" - "legacy_accessibility_node"
        val step = com.alipay.pi.data.model.TestStep(toolName = "phone_scroll", arguments = locator +
            mapOf("direction" to direction, "node_scope" to true, "recorded_node_scroll" to true))
        scope.launch {
            delay(300)
            executeStep(id, step) {
                val fresh = RecordingNodeTreeSnapshot.captureActive(service, target)
                val bounds = pick.selection.node.bounds
                val selected = fresh?.let { com.alipay.pi.testing.RecordingNodeSelectionPolicy.selectScrollable(it.nodes,
                    ((bounds.left.toLong() + bounds.right) / 2).toInt(), ((bounds.top.toLong() + bounds.bottom) / 2).toInt()) }
                recording.state.value.isRecording && recording.state.value.recordingId == id &&
                    fresh?.windowId == pick.snapshot.windowId && selected != null &&
                    selected.locator == pick.selection.locator && selected.node.bounds == bounds
            }
        }
    }

    private fun executeClick(id: String, target: String, pick: RecordingNodePickerOverlay.Pick, tool: String, count: Int = 1, input: String? = null) {
        val arguments = when (tool) {
            "phone_long_click_element" -> mapOf("duration_ms" to 500L)
            "phone_multi_click_element" -> mapOf("count" to count)
            "phone_legacy_input_node" -> mapOf("input_text" to input)
            else -> emptyMap()
        }
        val point = if (tool in setOf("phone_click_element_at", "phone_click_element_if_exists_at", "phone_long_click_element", "phone_multi_click_element")) pointInNode(pick) else emptyMap()
        val step = com.alipay.pi.data.model.TestStep(toolName = tool, arguments = pick.selection.locator + point + arguments)
        executeStep(id, step) { validatePickedNode(id, target, pick) }
    }

    private fun pointInNode(pick: RecordingNodePickerOverlay.Pick): Map<String, Double> {
        val bounds = pick.selection.node.bounds
        return mapOf("fraction_x" to (pick.x - bounds.left).toDouble() / (bounds.right - bounds.left),
            "fraction_y" to (pick.y - bounds.top).toDouble() / (bounds.bottom - bounds.top))
    }

    private fun validatePickedNode(id: String, target: String, pick: RecordingNodePickerOverlay.Pick): Boolean {
        val fresh = RecordingNodeTreeSnapshot.captureActive(service, target)
        val selected = fresh?.let {
            val x = pick.x; val y = pick.y
            if (pick.onlyScrollable) com.alipay.pi.testing.RecordingNodeSelectionPolicy.selectScrollable(it.nodes, x, y)
            else com.alipay.pi.testing.RecordingNodeSelectionPolicy.select(it.nodes, x, y)
        }
        return recording.state.value.isRecording && recording.state.value.recordingId == id &&
            fresh?.windowId == pick.snapshot.windowId && selected != null && selected.locator == pick.selection.locator &&
            selected.node.bounds == pick.selection.node.bounds
    }

    private suspend fun executeRegisteredStep(step: com.alipay.pi.data.model.TestStep, validate: () -> Boolean): com.alipay.pi.testing.ManualDispatchResult {
        val guard = com.alipay.pi.testing.RecordingManualTargetContext(validate)
        val call = com.alipay.pi.skill.ToolCall(step.id, step.toolName,
            com.google.gson.Gson().toJsonTree(step.arguments).asJsonObject)
        val response = withContext(guard) { skillRegistry.get().executeTool(call) }
        val result = when {
            response.isError && (response.content.startsWith("APPROVAL_REQUIRED") ||
                response.content == "Primary screen input is busy" ||
                response.content == "Phone action unavailable while an Agent session or live control is active" ||
                response.content == "Scroll direction unavailable for target" ||
                response.content == "Scroll target node not found or ambiguous" ||
                response.content == "Scroll target node unavailable" ||
                response.content == "Scroll target changed" ||
                response.content == "Node click target not found, ambiguous or unavailable" ||
                runCatching { com.google.gson.JsonParser.parseString(response.content).asJsonObject.get("code")?.asString == "element_not_found" }.getOrDefault(false) ||
                response.content == "Recording target changed before node lookup") -> com.alipay.pi.testing.ManualDispatchResult.REJECTED
            step.toolName == "phone_click_element_if_exists_at" && !response.isError && runCatching {
                com.google.gson.JsonParser.parseString(response.content).asJsonObject.get("clicked")?.asBoolean == false
            }.getOrDefault(false) -> com.alipay.pi.testing.ManualDispatchResult.REJECTED
            !response.isError && runCatching { com.google.gson.JsonParser.parseString(response.content)
                .asJsonObject.get("success")?.asBoolean == true }.getOrDefault(false) -> com.alipay.pi.testing.ManualDispatchResult.SUCCESS
            else -> com.alipay.pi.testing.ManualDispatchResult.UNCERTAIN
        }
        val reason = when {
            response.content == "Recording target changed before node lookup" -> "target_changed"
            response.content == "Node click target not found, ambiguous or unavailable" -> "node_unavailable"
            response.content.startsWith("APPROVAL_REQUIRED") -> "approval_required"
            response.content == "Primary screen input is busy" -> "input_busy"
            response.isError -> "tool_error"
            else -> "tool_result"
        }
        android.util.Log.i("RecordingActionOverlay", "manual_action=${step.toolName} result=$result reason=$reason")
        return result
    }

    private fun uncertainActionMessage(id: String): Int {
        val state = recording.state.value
        return if (state.recordingId == id && state.isRecording && state.isPaused) R.string.record_overlay_click_paused
        else R.string.record_overlay_click_uncertain
    }

    private fun executeStep(id: String, step: com.alipay.pi.data.model.TestStep, validate: () -> Boolean) {
        manualDispatchingId = id
        scope.launch {
            val settleMs = if (step.toolName in setOf("phone_scroll", "phone_swipe")) 1_500L else 300L
            val result = recording.dispatchManualAction(id, step, settle = { blockTouchesDuringSettlement(settleMs) }) {
                executeRegisteredStep(step, validate)
            }
            manualDispatchingId = null
            if (manualId == id) manualId = null
            restoreControls(id)
            val message = when (result) {
                com.alipay.pi.testing.ManualDispatchResult.SUCCESS -> R.string.record_overlay_click_added
                com.alipay.pi.testing.ManualDispatchResult.REJECTED -> R.string.record_overlay_click_rejected
                com.alipay.pi.testing.ManualDispatchResult.UNCERTAIN -> uncertainActionMessage(id)
            }
            Toast.makeText(service, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun executeInputSearch(id: String, target: String, pick: RecordingNodePickerOverlay.Pick, text: String) {
        val input = com.alipay.pi.data.model.TestStep(toolName = "phone_legacy_input_node",
            arguments = pick.selection.locator + mapOf("input_text" to text))
        val submit = com.alipay.pi.data.model.TestStep(toolName = "phone_press_enter", arguments = mapOf("legacy_editor_text" to text))
        manualDispatchingId = id
        scope.launch {
            val first = recording.dispatchManualAction(id, input, settle = { blockTouchesDuringSettlement(300L) }) {
                executeRegisteredStep(input) { validatePickedNode(id, target, pick) }
            }
            var result = first
            if (first == com.alipay.pi.testing.ManualDispatchResult.SUCCESS &&
                service.adbManager.isLocalConnected && recording.beginManualAction(id)) {
                result = recording.dispatchManualAction(id, submit, settle = { blockTouchesDuringSettlement(300L) }) {
                    executeRegisteredStep(submit) {
                        recording.state.value.isRecording && recording.state.value.recordingId == id &&
                            RecordingNodeTreeSnapshot.captureActive(service, target)?.windowId == pick.snapshot.windowId
                    }
                }
            } else if (first == com.alipay.pi.testing.ManualDispatchResult.SUCCESS) {
                result = com.alipay.pi.testing.ManualDispatchResult.REJECTED
            }
            manualDispatchingId = null
            if (manualId == id) manualId = null
            restoreControls(id)
            val message = when {
                result == com.alipay.pi.testing.ManualDispatchResult.UNCERTAIN -> uncertainActionMessage(id)
                first == com.alipay.pi.testing.ManualDispatchResult.SUCCESS && result != com.alipay.pi.testing.ManualDispatchResult.SUCCESS -> R.string.record_search_partial
                result == com.alipay.pi.testing.ManualDispatchResult.SUCCESS -> R.string.record_overlay_click_added
                result == com.alipay.pi.testing.ManualDispatchResult.REJECTED -> R.string.record_overlay_click_rejected
                else -> R.string.record_overlay_click_uncertain
            }
            Toast.makeText(service, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun focusedInputPick(target: String): RecordingNodePickerOverlay.Pick? {
        val root = service.rootInActiveWindow ?: return null
        val focus = try { com.alipay.pi.testing.FocusedInputSnapshot.fromAccessibilityRoot(root) }
            finally { @Suppress("DEPRECATION") root.recycle() }
        if (focus == null || focus.packageName != target) return null
        val snapshot = RecordingNodeTreeSnapshot.captureActive(service, target) ?: return null
        val node = snapshot.nodes.singleOrNull {
            val b = it.bounds
            "[${b.left},${b.top}][${b.right},${b.bottom}]" == focus.bounds &&
                it.resourceId.orEmpty() == focus.resourceId && it.description.orEmpty() == focus.description &&
                !it.sensitive && it.visible && it.enabled
        } ?: return null
        val x = ((node.bounds.left.toLong() + node.bounds.right) / 2).toInt()
        val y = ((node.bounds.top.toLong() + node.bounds.bottom) / 2).toInt()
        val selected = com.alipay.pi.testing.RecordingNodeSelectionPolicy.select(snapshot.nodes, x, y) ?: return null
        if (selected.node != node || selected.locator.containsKey("text")) return null
        return RecordingNodePickerOverlay.Pick(snapshot, selected, x, y)
    }

    private fun executeClickAndInput(id: String, target: String, pick: RecordingNodePickerOverlay.Pick, text: String) {
        val click = com.alipay.pi.data.model.TestStep(toolName = "phone_click_element_at", arguments = pick.selection.locator + pointInNode(pick))
        manualDispatchingId = id
        scope.launch {
            val first = recording.dispatchManualAction(id, click, settle = { blockTouchesDuringSettlement(300L) }) {
                executeRegisteredStep(click) { validatePickedNode(id, target, pick) }
            }
            var result = first
            if (first == com.alipay.pi.testing.ManualDispatchResult.SUCCESS) {
                val focus = focusedInputPick(target)
                if (focus != null && recording.beginManualAction(id)) {
                    val input = com.alipay.pi.data.model.TestStep(toolName = "phone_legacy_input_node", arguments = focus.selection.locator +
                        mapOf("input_text" to text, "require_input_focus" to true))
                    result = recording.dispatchManualAction(id, input, settle = { blockTouchesDuringSettlement(300L) }) {
                        executeRegisteredStep(input) { validatePickedNode(id, target, focus) }
                    }
                } else result = com.alipay.pi.testing.ManualDispatchResult.REJECTED
            }
            manualDispatchingId = null
            if (manualId == id) manualId = null
            restoreControls(id)
            val message = when {
                result == com.alipay.pi.testing.ManualDispatchResult.UNCERTAIN -> uncertainActionMessage(id)
                first == com.alipay.pi.testing.ManualDispatchResult.SUCCESS && result != com.alipay.pi.testing.ManualDispatchResult.SUCCESS -> R.string.record_click_input_partial
                result == com.alipay.pi.testing.ManualDispatchResult.SUCCESS -> R.string.record_overlay_click_added
                result == com.alipay.pi.testing.ManualDispatchResult.REJECTED -> R.string.record_overlay_click_rejected
                else -> R.string.record_overlay_click_uncertain
            }
            Toast.makeText(service, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun configureInput(id: String, target: String, pick: RecordingNodePickerOverlay.Pick, search: Boolean = false, clickFirst: Boolean = false, focusedOnly: Boolean = false) {
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val input = EditText(context).apply {
            hint = service.getString(R.string.record_overlay_input_hint)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(if (search) R.string.record_overlay_input_search else if (clickFirst) R.string.record_overlay_click_input else R.string.record_overlay_input)
            .setMessage(if (search) R.string.record_search_dispatch_notice else R.string.record_overlay_input_notice).setView(input)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text.toString()
                if (text.isEmpty() || text.length > 4000) {
                    input.error = service.getString(R.string.record_overlay_input_invalid)
                    return@setOnClickListener
                }
                if (search && !com.alipay.pi.testing.LegacyAdbTextPolicy.supportsUnicode(text)) {
                    input.error = service.getString(R.string.record_search_text_invalid)
                    return@setOnClickListener
                }
                if (search && !service.adbManager.isLocalConnected) {
                    input.error = service.getString(R.string.record_search_local_adb_required)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    if (clickFirst) executeClickAndInput(id, target, pick, text)
                    else if (search) executeInputSearch(id, target, pick, text)
                    else if (focusedOnly) {
                        val step = com.alipay.pi.data.model.TestStep(toolName = "phone_legacy_input_node", arguments = pick.selection.locator +
                            mapOf("input_text" to text, "require_input_focus" to true))
                        executeStep(id, step) { validatePickedNode(id, target, pick) }
                    }
                    else executeClick(id, target, pick, "phone_legacy_input_node", input = text)
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureMultiClick(id: String, target: String, pick: RecordingNodePickerOverlay.Pick) {
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val count = EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("2")
            hint = service.getString(R.string.record_overlay_multi_count)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_multi_click)
            .setView(count).setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val number = count.text.toString().toIntOrNull()
                if (number == null || number !in 2..10) {
                    count.error = service.getString(R.string.record_overlay_multi_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    executeClick(id, target, pick, "phone_multi_click_element", number)
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun blockTouchesDuringSettlement(durationMs: Long): Boolean {
        val shield = FrameLayout(service).apply {
            setBackgroundColor(Color.argb(32, 0, 0, 0))
            setOnTouchListener { _, _ -> true }
            addView(TextView(service).apply {
                setText(R.string.record_overlay_processing)
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.DKGRAY)
                val padding = (12 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding, padding, padding)
            }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        if (runCatching { manager.addView(shield, params) }.isFailure) return false
        delay(durationMs)
        return runCatching { manager.removeView(shield) }.isSuccess
    }

    private fun configureWait(id: String, target: String, pick: RecordingNodePickerOverlay.Pick) {
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        val timeout = EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("10000")
            hint = service.getString(R.string.record_overlay_wait_timeout)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_wait)
            .setView(timeout).setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null).create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener { dialog = null; if (!confirmed) finishManual(id) }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ms = timeout.text.toString().toLongOrNull()
                if (ms == null || ms !in 0L..60_000L) {
                    timeout.error = service.getString(R.string.record_overlay_wait_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    val fresh = RecordingNodeTreeSnapshot.captureActive(service, target)
                    val b = pick.selection.node.bounds
                    val selected = fresh?.let { com.alipay.pi.testing.RecordingNodeSelectionPolicy.select(
                        it.nodes, ((b.left.toLong() + b.right) / 2).toInt(), ((b.top.toLong() + b.bottom) / 2).toInt()) }
                    val step = com.alipay.pi.data.model.TestStep(toolName = "phone_reveal_and_wait_for_element",
                        arguments = pick.selection.locator + mapOf("timeout_ms" to ms))
                    if (fresh?.windowId != pick.snapshot.windowId || selected != pick.selection ||
                        !recording.finishManualAction(id, step)) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_overlay_wait_added, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun configureAssertion(id: String, target: String, pick: RecordingNodePickerOverlay.Pick) {
        if (manualId != id || recording.state.value.recordingId != id || !recording.state.value.isRecording) {
            finishManual(id)
            return
        }
        val selected = pick.selection.node
        val fields = listOfNotNull(
            selected.text?.let { "text" to R.string.record_assert_field_text },
            selected.description?.let { "description" to R.string.record_assert_field_description },
            selected.resourceId?.let { "resourceId" to R.string.record_assert_field_id }
        )
        if (fields.isEmpty()) { finishManual(id); return }
        val modes = listOf(
            "assert_accurate" to R.string.record_assert_mode_exact,
            "assert_contain" to R.string.record_assert_mode_contains,
            "assert_regular" to R.string.record_assert_mode_regex,
            "assert_dayu" to R.string.record_assert_mode_gt,
            "assert_dayuAndEqual" to R.string.record_assert_mode_gte,
            "assert_equal" to R.string.record_assert_mode_equal,
            "assert_xiaoyu" to R.string.record_assert_mode_lt,
            "assert_xiaoyuAndEqual" to R.string.record_assert_mode_lte
        )
        val context = ContextThemeWrapper(service, android.R.style.Theme_Material_Light_Dialog_Alert)
        fun spinner(labels: List<String>) = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, labels)
        }
        val field = spinner(fields.map { service.getString(it.second) })
        val mode = spinner(modes.map { service.getString(it.second) })
        val expected = EditText(context).apply {
            hint = service.getString(R.string.record_assert_expected)
            setSingleLine(true)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, 0, pad, 0)
            addView(field); addView(mode); addView(expected)
        }
        var confirmed = false
        val current = AlertDialog.Builder(context).setTitle(R.string.record_overlay_assert)
            .setView(content)
            .setNegativeButton(R.string.common_cancel) { _, _ -> }
            .setPositiveButton(R.string.common_save, null)
            .create()
        current.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        current.setOnDismissListener {
            dialog = null
            if (!confirmed) finishManual(id)
        }
        try {
            dialog = current
            current.show()
            current.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val step = RecordingAssertionStepFactory.create(pick.selection,
                    fields[field.selectedItemPosition].first, modes[mode.selectedItemPosition].first, expected.text.toString())
                if (step == null) {
                    expected.error = service.getString(R.string.record_assert_invalid)
                    return@setOnClickListener
                }
                confirmed = true
                current.dismiss()
                scope.launch {
                    delay(300)
                    val fresh = RecordingNodeTreeSnapshot.captureActive(service, target)
                    val bounds = pick.selection.node.bounds
                    val currentSelection = fresh?.let { com.alipay.pi.testing.RecordingNodeSelectionPolicy.select(
                        it.nodes, ((bounds.left.toLong() + bounds.right) / 2).toInt(),
                        ((bounds.top.toLong() + bounds.bottom) / 2).toInt()) }
                    if (fresh?.windowId != pick.snapshot.windowId || currentSelection != pick.selection ||
                        !recording.finishManualAction(id, step)) {
                        finishManual(id)
                        Toast.makeText(service, R.string.record_picker_unavailable, Toast.LENGTH_LONG).show()
                    } else {
                        manualId = null
                        restoreControls(id)
                        Toast.makeText(service, R.string.record_assert_added, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (_: Exception) {
            dialog = null
            finishManual(id)
            Toast.makeText(service, R.string.record_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun finishManual(id: String) {
        if (manualId != id || manualDispatchingId == id) return
        manualId = null
        recording.finishManualAction(id, null)
        restoreControls(id)
    }

    private fun claimManualAction(id: String): Boolean {
        if (manualId == id) { touchBlocker?.visibility = View.GONE; return true }
        if (manualId != null || !recording.beginManualAction(id)) return false
        manualId = id
        touchBlocker?.visibility = View.GONE
        return true
    }

    private fun restoreControls(id: String) {
        if (activeId == id && recording.state.value.isRecording && recording.state.value.recordingId == id) {
            controls?.visibility = View.VISIBLE
            updateTouchBlocker()
            scheduleWindowRecheck()
        }
    }

    fun onWindowChanged() {
        updateTouchBlocker()
        scheduleWindowRecheck()
    }

    private fun scheduleWindowRecheck() {
        windowRecheck?.cancel()
        val id = activeId ?: return
        windowRecheck = scope.launch {
            var interval = 100L
            while (true) {
                val state = recording.state.value
                if (activeId != id || !state.isRecording || state.recordingId != id || state.isPaused || manualId != null || dialog != null) return@launch
                if (touchBlocker?.visibility == View.VISIBLE) return@launch
                delay(interval)
                if (activeId != id || !recording.state.value.isRecording || recording.state.value.recordingId != id) return@launch
                updateTouchBlocker()
                interval = (interval * 2).coerceAtMost(5_000L)
            }
        }
    }

    private fun updateTouchBlocker() {
        val blocker = touchBlocker ?: return
        val state = recording.state.value
        val foreground = foregroundPackage()
        val enabled = state.isRecording && !state.isPaused && state.recordingId == activeId &&
            manualId == null && foreground == state.targetPackage
        blocker.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    private fun clear() {
        windowRecheck?.cancel()
        windowRecheck = null
        nodeHighlight.hide()
        picker.dismiss()
        dialog?.dismiss()
        dialog = null
        manualId?.let(::finishManual)
        controls?.let { runCatching { manager.removeView(it) } }
        touchBlocker?.let { runCatching { manager.removeView(it) } }
        touchBlocker = null
        controls = null
        nodeButton = null
        globalButton = null
        pauseButton = null
        activeId = null
    }

    fun destroy() {
        clear()
        scope.cancel()
    }
}
