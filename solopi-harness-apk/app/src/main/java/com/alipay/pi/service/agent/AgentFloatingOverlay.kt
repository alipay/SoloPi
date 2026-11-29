package com.alipay.pi.service.agent

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ImageButton
import android.widget.Button
import android.widget.ScrollView
import com.alipay.pi.ui.chat.SecondaryReviewRequest
import com.alipay.pi.ui.chat.SecondaryReviewStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/**
 * Manages a floating overlay window that shows the current agent execution state
 * on top of all other apps. Requires [Settings.canDrawOverlays] permission.
 *
 * The overlay is a small pill-shaped view with a pulsing dot, state text,
 * and a tap action to bring the app back to foreground.
 *
 * Lifecycle:
 * - [show]: Adds the overlay to the WindowManager
 * - [hide]: Removes the overlay from the WindowManager
 * - Automatically updates when [AgentExecutionService.agentState] changes
 */
class AgentFloatingOverlay(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var stateTextView: TextView? = null
    private var dotView: View? = null
    private var previewView: ImageView? = null
    private var isShowing = false
    private var reviewView: View? = null
    private var reviewBitmap: Bitmap? = null

    // Pulse animation
    private var pulseRunnable: Runnable? = null
    private var pulseAlpha = 1.0f
    private var pulseDirection = -1

    companion object {
        private const val TAG = "AgentFloatingOverlay"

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
    fun show(stateFlow: StateFlow<AgentState>, previewFlow: StateFlow<Bitmap?>) {
        if (!hasPermission(context)) return
        if (isShowing) return

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        overlayView = createOverlayView().also { view ->
            stateTextView = view.findViewById(android.R.id.text1)
            dotView = view.findViewById(android.R.id.icon1)

            val params = createLayoutParams()
            wm.addView(view, params)
            isShowing = true

            // Start pulse animation
            startPulseAnimation()

            // Observe state changes
            scope.launch {
                stateFlow.collect { state ->
                    updateState(state)
                }
            }
            scope.launch {
                previewFlow.collect { frame ->
                    previewView?.setImageBitmap(frame)
                    previewView?.visibility = if (frame == null) View.GONE else View.VISIBLE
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
        dotView = null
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
            text = listOf(context.getString(stage),
                context.getString(com.alipay.pi.R.string.secondary_review_contact, request.details.contact),
                context.getString(com.alipay.pi.R.string.secondary_review_message, request.details.text)).joinToString("\n")
        }
        val detailsScroll = ScrollView(context).apply { addView(details) }
        panel.addView(detailsScroll, LinearLayout.LayoutParams(-1, (120 * density).toInt()))
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
            contentDescription = context.getString(com.alipay.pi.R.string.secondary_review_title)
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
            text = context.getString(com.alipay.pi.R.string.secondary_review_reject)
            setOnClickListener { respond(false) }
        })
        buttons.addView(Button(context).apply {
            text = context.getString(com.alipay.pi.R.string.secondary_review_confirm)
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
        val density = context.resources.displayMetrics.density
        val overlayWidth = minOf((224 * density).toInt(), context.resources.displayMetrics.widthPixels - (16 * density).toInt())

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = createPillBackground()
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(overlayWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
            val pxH = (8 * density).toInt()
            val pxV = (4 * density).toInt()
            setPadding(pxH, pxV, pxH, pxV)
        }

        // Pulsing dot
        val dot = View(context).apply {
            id = android.R.id.icon1
            val size = (8 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
        }
        val dotWrapper = FrameLayout(context).apply {
            addView(dot)
            val dotMargin = (6 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dotMargin }
        }

        // State text
        val text = TextView(context).apply {
            id = android.R.id.text1
            setTextColor(0xFF333333.toInt())
            val textSize = 12f // sp
            setTextSize(textSize)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        header.addView(dotWrapper)
        header.addView(text)
        header.addView(ImageButton(context).apply {
            setImageDrawable(android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                setColor(android.graphics.Color.DKGRAY)
                setSize((14 * density).toInt(), (14 * density).toInt())
            })
            contentDescription = context.getString(com.alipay.pi.R.string.chat_stop_execution)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setOnClickListener { AgentExecutionService.requestStop() }
            layoutParams = LinearLayout.LayoutParams((48 * density).toInt(), (48 * density).toInt())
        })
        container.addView(header)
        previewView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            contentDescription = context.getString(com.alipay.pi.R.string.secondary_display_preview)
            layoutParams = LinearLayout.LayoutParams(minOf((160 * density).toInt(), overlayWidth), (240 * density).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        container.addView(previewView)

        // Tap to bring app to foreground
        container.setOnClickListener {
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                context.startActivity(intent)
            }
        }

        // Drag to reposition
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0
        var initialTouchY = 0
        var isDragging = false

        container.setOnTouchListener { v, event ->
            val wm = windowManager ?: return@setOnTouchListener false
            val params = v.layoutParams as? WindowManager.LayoutParams ?: return@setOnTouchListener false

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
                    if (dx * dx + dy * dy > 25 * density * density) {
                        isDragging = true
                    }
                    if (isDragging) {
                        params.x = initialX - dx
                        params.y = initialY + dy
                        wm.updateViewLayout(v, params)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }

        return container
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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            // Center vertically within the status bar area
            val statusBarHeight = context.resources.getIdentifier(
                "status_bar_height", "dimen", "android"
            ).let { resId ->
                if (resId > 0) context.resources.getDimensionPixelSize(resId) else 0
            }
            y = statusBarHeight / 2
        }
    }

    @SuppressLint("PrivateApi")
    private fun createPillBackground(): android.graphics.drawable.GradientDrawable {
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setColor(0xF0FFFFFF.toInt()) // Semi-transparent white
            cornerRadius = 16f * context.resources.displayMetrics.density
            // Add subtle border
            setStroke(
                (1 * context.resources.displayMetrics.density).toInt(),
                0x20000000
            )
            // Shadow-like elevation via padding is handled by the system
        }
    }

    // --- State Update ---

    private fun updateState(state: AgentState) {
        if (!isShowing) return
        stateTextView?.text = state.description
        dotView?.setBackgroundColor(dotColorForState(state))
        // Reset pulse
        pulseAlpha = 1.0f
        dotView?.alpha = pulseAlpha
    }

    private fun dotColorForState(state: AgentState): Int {
        return when (state) {
            AgentState.IDLE -> 0xFF9E9E9E.toInt()  // Gray
            AgentState.THINKING -> 0xFF2196F3.toInt()  // Blue
            AgentState.EXECUTING_TOOLS -> 0xFFFF9800.toInt() // Orange
            AgentState.WAITING_FOR_RESPONSE -> 0xFF9C27B0.toInt() // Purple
        }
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
                dotView?.alpha = pulseAlpha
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
