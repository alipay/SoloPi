package com.alipay.pi.service.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ImageButton
import android.widget.Button
import android.widget.ScrollView
import com.alipay.pi.R
import com.alipay.pi.data.model.AppLanguage
import com.alipay.pi.ui.MainActivity
import com.alipay.pi.ui.chat.SecondaryReviewRequest
import com.alipay.pi.ui.chat.SecondaryReviewStage
import com.alipay.pi.ui.chat.TakeoverAction
import com.alipay.pi.ui.chat.TakeoverPrompt
import com.alipay.pi.ui.chat.TakeoverStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlin.math.roundToInt

/**
 * Manages a floating overlay window that shows the current agent execution state
 * on top of all other apps. Requires [Settings.canDrawOverlays] permission.
 *
 * Tap the status pill to open the preview and task controls.
 * Manual control puts stop and return controls in the header.
 *
 * Lifecycle:
 * - [show]: Adds the overlay to the WindowManager
 * - [hide]: Removes the overlay from the WindowManager
 * - Automatically updates when [AgentExecutionService.agentState] changes
 */
class AgentFloatingOverlay(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val expanded = MutableStateFlow(false)
    private val textResources = AppLanguage.selectedTags(context).let { tags ->
        // The service context can still have the system locale after a cold start.
        if (tags.isBlank()) context.resources else context.createConfigurationContext(
            Configuration().apply { setLocales(LocaleList.forLanguageTags(tags)) },
        ).resources
    }

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var stateTextView: TextView? = null
    private var statusRing: View? = null
    private var headerView: View? = null
    private var collapseIndicator: ImageView? = null
    private var expandedContent: View? = null
    private var cardStopButton: ImageButton? = null
    private var manualActions: View? = null
    private var manualStopButton: Button? = null
    private var returnControlButton: Button? = null
    private var previewView: ImageView? = null
    private var isShowing = false
    private var reviewView: View? = null
    private var reviewBitmap: Bitmap? = null

    // Pulse animation
    private var pulseRunnable: Runnable? = null
    private var pulseAlpha = 1.0f
    private var pulseDirection = -1
    private var statusRingColor = Color.TRANSPARENT

    companion object {
        /** Check if overlay permission is granted. */
        fun hasPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true
            }
        }
    }

    /**
     * Show the floating overlay. If overlay permission is not granted, does nothing.
     * @param stateFlow The agent state flow to observe for updates.
     */
    fun show(stateFlow: StateFlow<AgentState>, previewFlow: StateFlow<Bitmap?>, visibility: Flow<Boolean>) {
        if (!hasPermission(context)) return
        if (isShowing) return

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        overlayView = createOverlayView().also { view ->
            view.visibility = View.GONE

            val params = createLayoutParams()
            wm.addView(view, params)
            isShowing = true

            // Start pulse animation
            startPulseAnimation()

            val takeover = AgentExecutionService.takeoverPrompt
            scope.launch {
                combine(stateFlow, takeover, expanded, ::Triple).collect { (state, prompt, open) ->
                    renderControls(state, prompt, open)
                }
            }
            scope.launch {
                combine(previewFlow, takeover, expanded) { frame, prompt, open ->
                    frame.takeIf { open && prompt?.stage != TakeoverStage.USER_CONTROL }
                }.distinctUntilChanged().collect(::updatePreview)
            }
            scope.launch {
                visibility.collect { show ->
                    view.visibility = if (show) View.VISIBLE else View.GONE
                }
            }
        }
    }

    /**
     * Hide and remove the floating overlay.
     */
    fun hide() {
        if (!isShowing) return
        hideReview()
        stopPulseAnimation()
        scope.cancel()
        try {
            overlayView?.let { windowManager?.removeView(it) }
        } catch (e: Exception) {
            // View not attached — ignore
        }
        overlayView = null
        stateTextView = null
        statusRing = null
        headerView = null
        collapseIndicator = null
        expandedContent = null
        cardStopButton = null
        manualActions = null
        manualStopButton = null
        returnControlButton = null
        previewView = null
        windowManager = null
        isShowing = false
    }

    /** Displays the supplied review frame without taking keyboard focus. */
    internal fun showReview(request: SecondaryReviewRequest, respond: (Boolean) -> Unit): Boolean {
        hideReview()
        val wm = windowManager ?: return false
        val bitmap = BitmapFactory.decodeByteArray(request.image, 0, request.image.size) ?: return false
        val density = context.resources.displayMetrics.density
        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels - 32 * density).toInt().coerceAtLeast(1)
        val height = (metrics.heightPixels - 120 * density).toInt().coerceAtLeast(1)
        val padding = (12 * density).toInt()
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            setBackgroundColor(Color.WHITE)
        }
        panel.addView(Button(context).apply {
            text = textResources.getString(R.string.chat_stop_execution)
            setOnClickListener {
                isEnabled = false
                AgentExecutionService.requestStop()
            }
        }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
        val stage = when (request.details.stage) {
            SecondaryReviewStage.BEFORE_INPUT -> com.alipay.pi.R.string.secondary_review_before_input
            SecondaryReviewStage.AFTER_FOCUS -> com.alipay.pi.R.string.secondary_review_after_focus
            SecondaryReviewStage.ALREADY_FOCUSED -> com.alipay.pi.R.string.secondary_review_already_focused
            SecondaryReviewStage.BEFORE_SEND -> com.alipay.pi.R.string.secondary_review_before_send
            SecondaryReviewStage.AFTER_SEND -> com.alipay.pi.R.string.secondary_review_after_send
        }
        val details = TextView(context).apply {
            setTextColor(Color.BLACK)
            textSize = 16f
            text = listOf(textResources.getString(stage),
                textResources.getString(com.alipay.pi.R.string.secondary_review_contact, request.details.contact),
                textResources.getString(com.alipay.pi.R.string.secondary_review_message, request.details.text)).joinToString("\n")
        }
        val detailsScroll = ScrollView(context).apply { addView(details) }
        panel.addView(detailsScroll, LinearLayout.LayoutParams(-1, (120 * density).toInt()))
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
            contentDescription = textResources.getString(com.alipay.pi.R.string.secondary_review_title)
        }
        val imageFrame = FrameLayout(context).apply {
            clipChildren = true
            addView(image, FrameLayout.LayoutParams(-1, -1))
        }
        panel.addView(imageFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        installReviewZoom(image)
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        buttons.addView(Button(context).apply {
            text = textResources.getString(com.alipay.pi.R.string.secondary_review_reject)
            setOnClickListener { respond(false) }
        })
        buttons.addView(Button(context).apply {
            text = textResources.getString(com.alipay.pi.R.string.secondary_review_confirm)
            setOnClickListener { respond(true) }
        })
        panel.addView(buttons)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        val params = WindowManager.LayoutParams(width, height, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER }
        return try {
            wm.addView(panel, params)
            reviewBitmap = bitmap
            reviewView = panel
            true
        } catch (_: Exception) {
            bitmap.recycle()
            false
        }
    }

    internal fun hideReview() {
        reviewView?.let { view -> runCatching { windowManager?.removeViewImmediate(view) } }
        reviewView = null
        reviewBitmap?.recycle()
        reviewBitmap = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installReviewZoom(image: ImageView) {
        var scale = 1f
        var lastX = 0f
        var lastY = 0f
        val detector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scale = (scale * detector.scaleFactor).coerceIn(1f, 4f)
                image.scaleX = scale
                image.scaleY = scale
                if (scale == 1f) { image.translationX = 0f; image.translationY = 0f }
                return true
            }
        })
        image.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { lastX = event.x; lastY = event.y }
                android.view.MotionEvent.ACTION_MOVE -> if (!detector.isInProgress && scale > 1f) {
                    val limitX = image.width * (scale - 1f) / 2f
                    val limitY = image.height * (scale - 1f) / 2f
                    image.translationX = (image.translationX + event.x - lastX).coerceIn(-limitX, limitX)
                    image.translationY = (image.translationY + event.y - lastY).coerceIn(-limitY, limitY)
                    lastX = event.x; lastY = event.y
                }
            }
            true
        }
    }

    // --- View Construction ---

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlayView(): View {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(4).toFloat()
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            setPaddingRelative(dp(8), 0, dp(8), 0)
            isFocusable = true
            setOnClickListener { expanded.value = !expanded.value }
        }.also { headerView = it }

        val badge = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        statusRing = View(context).also { badge.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        badge.addView(ImageView(context).apply {
            setImageResource(R.mipmap.ic_launcher)
            background = roundedBackground(color(R.color.workspace_surface_low), 12)
            clipToOutline = true
        }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        header.addView(badge)

        stateTextView = TextView(context).apply {
            setTextColor(color(R.color.workspace_on_surface))
            textSize = 12f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(100)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(-2, -2, 1f).apply { marginStart = dp(8) }
        }.also(header::addView)
        collapseIndicator = ImageView(context).apply {
            setImageResource(R.drawable.ic_agent_overlay_collapse)
            setColorFilter(color(R.color.workspace_on_surface_variant))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) }
        }.also(header::addView)
        manualActions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            manualStopButton = createTextAction(R.string.agent_overlay_stop).apply {
                setOnClickListener { AgentExecutionService.requestStop() }
            }.also(::addView)
            returnControlButton = createTextAction(R.string.agent_overlay_resume, primary = true).also(::addView)
        }.also(header::addView)
        container.addView(header)

        val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            visibility = View.GONE
        }
        previewView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            contentDescription = textResources.getString(R.string.secondary_display_preview)
            background = roundedBackground(color(R.color.workspace_surface_low), 8)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(0, 0).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                marginStart = dp(6)
                marginEnd = dp(6)
            }
        }.also(details::addView)
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setPaddingRelative(dp(4), 0, dp(4), 0)
            addView(createTextAction(R.string.agent_overlay_open_chat).apply {
                setOnClickListener { openChat() }
            })
            cardStopButton = createStopButton().also(::addView)
        }
        details.addView(footer)
        container.addView(details)
        expandedContent = details

        // Drag to reposition
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0
        var initialTouchY = 0
        var isDragging = false

        header.setOnTouchListener { v, event ->
            val wm = windowManager ?: return@setOnTouchListener false
            val params = container.layoutParams as? WindowManager.LayoutParams ?: return@setOnTouchListener false

            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX.toInt()
                    initialTouchY = event.rawY.toInt()
                    isDragging = false
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX.toInt() - initialTouchX
                    val dy = event.rawY.toInt() - initialTouchY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val metrics = context.resources.displayMetrics
                        // With right gravity, x is the inset from the right edge.
                        params.x = (initialX - dx).coerceIn(0, (metrics.widthPixels - container.width).coerceAtLeast(0))
                        params.y = (initialY + dy).coerceAtLeast(0)
                        wm.updateViewLayout(container, params)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (!isDragging && v.isClickable) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }

        return container
    }

    private fun openChat() {
        expanded.value = false
        context.startActivity(Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_NAV_TAB, "chat")
        })
    }

    private fun createTextAction(label: Int, primary: Boolean = false): Button =
        Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            text = textResources.getText(label)
            isAllCaps = false
            textSize = 12f
            setTextColor(color(if (primary) R.color.workspace_on_primary else R.color.workspace_on_surface_variant))
            minimumWidth = dp(48)
            minWidth = dp(48)
            minimumHeight = dp(48)
            minHeight = dp(48)
            if (primary) {
                val fill = RippleDrawable(
                    ColorStateList.valueOf(0x33FFFFFF),
                    roundedBackground(color(R.color.workspace_primary), 10),
                    null,
                )
                background = InsetDrawable(fill, 0, dp(5), 0, dp(5))
            }
            setPaddingRelative(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(-2, -2)
        }

    private fun createStopButton(): ImageButton = ImageButton(context).apply {
        setImageResource(R.drawable.ic_agent_overlay_stop)
        setColorFilter(color(R.color.workspace_on_surface))
        contentDescription = textResources.getString(R.string.chat_stop_execution)
        background = RippleDrawable(
            ColorStateList.valueOf(color(R.color.workspace_outline_variant)),
            null,
            roundedBackground(Color.WHITE, 10),
        )
        setOnClickListener { AgentExecutionService.requestStop() }
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
    }

    private fun color(resource: Int): Int = context.getColor(resource)

    private fun roundedBackground(fill: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    private fun maxOverlayWidth(): Int =
        minOf(dp(184), (context.resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(1))

    private fun updatePreview(frame: Bitmap?) {
        val preview = previewView ?: return
        if (frame == null) {
            preview.visibility = View.GONE
            preview.setImageDrawable(null)
            return
        }
        val maxWidth = (maxOverlayWidth() - dp(6) * 2).coerceAtLeast(1)
        val maxHeight = minOf(dp(240), (context.resources.displayMetrics.heightPixels - dp(128)).coerceAtLeast(1))
        val scale = minOf(maxWidth.toFloat() / frame.width, maxHeight.toFloat() / frame.height)
        val width = (frame.width * scale).roundToInt().coerceAtLeast(1)
        val height = (frame.height * scale).roundToInt().coerceAtLeast(1)
        val layout = preview.layoutParams
        if (layout.width != width || layout.height != height) {
            layout.width = width
            layout.height = height
            preview.layoutParams = layout
        }
        preview.setImageBitmap(frame)
        preview.visibility = View.VISIBLE
    }

    private fun createLayoutParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            x = dp(8)
            y = dp(64) // Below the app bar, with room for controls at the top edge.
            setTitle("SoloPi Agent")
        }
    }

    // --- State Update ---

    private fun renderControls(state: AgentState, prompt: TakeoverPrompt?, open: Boolean) {
        if (!isShowing) return
        val manualPrompt = prompt?.takeIf { it.stage == TakeoverStage.USER_CONTROL }
        val manual = manualPrompt != null
        val showDetails = open && !manual
        val canStop = state != AgentState.STOPPING && state != AgentState.IDLE
        if (manual && open) expanded.value = false

        val statusLabel = when (state) {
            AgentState.IDLE -> null
            AgentState.THINKING -> textResources.getString(R.string.agent_overlay_thinking)
            AgentState.EXECUTING_TOOLS -> textResources.getString(R.string.agent_overlay_running)
            AgentState.WAITING_FOR_RESPONSE -> textResources.getString(R.string.agent_overlay_waiting)
            AgentState.STOPPING -> textResources.getString(R.string.chat_execution_stopping)
        }
        val displayedStatus = if (manual && canStop) {
            textResources.getString(R.string.agent_overlay_manual_control)
        } else {
            statusLabel
        }
        val showStatus = (manual || (showDetails && state != AgentState.EXECUTING_TOOLS)) && displayedStatus != null
        stateTextView?.apply {
            text = displayedStatus.takeIf { showStatus }
            visibility = when {
                showStatus -> View.VISIBLE
                showDetails -> View.INVISIBLE
                else -> View.GONE
            }
        }
        collapseIndicator?.visibility = if (showDetails) View.VISIBLE else View.GONE
        headerView?.apply {
            isClickable = !manual
            isFocusable = !manual
            contentDescription = if (manual) null else listOfNotNull(
                displayedStatus,
                textResources.getString(if (showDetails) R.string.chat_collapse else R.string.agent_overlay_expand),
            ).joinToString(", ")
        }
        stateTextView?.importantForAccessibility = if (manual) {
            View.IMPORTANT_FOR_ACCESSIBILITY_YES
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        overlayView?.background = roundedBackground(color(R.color.workspace_surface), if (manual || showDetails) 16 else 24).apply {
            setStroke(dp(1), color(R.color.workspace_outline_variant))
        }
        expandedContent?.visibility = if (showDetails) View.VISIBLE else View.GONE
        cardStopButton?.isEnabled = canStop
        manualActions?.visibility = if (manual) View.VISIBLE else View.GONE
        manualStopButton?.isEnabled = canStop
        returnControlButton?.apply {
            isEnabled = canStop
            setOnClickListener {
                manualPrompt?.let { AgentExecutionService.respondTakeover(it.id, TakeoverAction.RETURN) }
            }
        }
        val ringColor = when {
            !canStop -> color(R.color.workspace_outline)
            manual || state == AgentState.WAITING_FOR_RESPONSE -> 0xFFB47A23.toInt()
            else -> color(R.color.workspace_primary)
        }
        if (ringColor != statusRingColor) {
            statusRingColor = ringColor
            statusRing?.background = roundedBackground(Color.TRANSPARENT, 16).apply { setStroke(dp(2), ringColor) }
        }
        pulseAlpha = 1f
        statusRing?.alpha = pulseAlpha
    }

    // --- Pulse Animation ---

    private fun startPulseAnimation() {
        stopPulseAnimation()
        val handler = Handler(Looper.getMainLooper())
        pulseRunnable = object : Runnable {
            override fun run() {
                if (!isShowing) return
                pulseAlpha += pulseDirection * 0.05f
                if (pulseAlpha <= 0.3f) {
                    pulseAlpha = 0.3f
                    pulseDirection = 1
                } else if (pulseAlpha >= 1.0f) {
                    pulseAlpha = 1.0f
                    pulseDirection = -1
                }
                statusRing?.alpha = pulseAlpha
                handler.postDelayed(this, 40L) // ~25fps
            }
        }
        handler.postDelayed(pulseRunnable!!, 40L)
    }

    private fun stopPulseAnimation() {
        pulseRunnable?.let {
            Handler(Looper.getMainLooper()).removeCallbacks(it)
        }
        pulseRunnable = null
    }
}
