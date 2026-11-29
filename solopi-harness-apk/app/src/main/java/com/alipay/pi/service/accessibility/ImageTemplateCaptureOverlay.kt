package com.alipay.pi.service.accessibility

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.testing.ImageTemplateAction
import com.alipay.pi.testing.ImageTemplateCaptureFiles
import com.alipay.pi.testing.ImageTemplateLimits
import com.alipay.pi.ui.test.ImageTemplateEditorActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Accessibility overlay used to capture a target screen without recording the capture control. */
internal class ImageTemplateCaptureOverlay(
    private val service: AccessibilityCoreService,
    private val adbFallbackExecutor: AdbFallbackExecutor
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager = service.getSystemService(WindowManager::class.java)
    private var overlayView: View? = null
    private var activeRequest: Request? = null

    fun show(
        caseId: String,
        stepId: String?,
        action: ImageTemplateAction,
        threshold: Double
    ): Boolean {
        dismiss()
        val request = Request(caseId, stepId, action, threshold)
        activeRequest = request
        val density = service.resources.displayMetrics.density
        val container = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.WHITE)
                cornerRadius = 8f * density
                setStroke(maxOf(1, density.roundToInt()), Color.rgb(33, 150, 243))
            }
        }
        val buttonSize = (52 * density).roundToInt()
        val camera = imageButton(
            icon = android.R.drawable.ic_menu_camera,
            description = "采集图像模板"
        ).apply {
            setOnClickListener { capture(request) }
        }
        val close = imageButton(
            icon = android.R.drawable.ic_menu_close_clear_cancel,
            description = "取消采集"
        ).apply {
            setOnClickListener { dismiss() }
        }
        container.addView(camera, LinearLayout.LayoutParams(buttonSize, buttonSize))
        container.addView(close, LinearLayout.LayoutParams(buttonSize, buttonSize))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (12 * density).roundToInt()
            y = (96 * density).roundToInt()
        }
        return runCatching {
            windowManager.addView(container, params)
            overlayView = container
            true
        }.getOrElse {
            activeRequest = null
            Toast.makeText(service, "无法显示图像采集控件", Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun dismiss() {
        overlayView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        overlayView = null
        activeRequest = null
    }

    fun destroy() {
        dismiss()
        scope.cancel()
    }

    private fun capture(request: Request) {
        if (activeRequest != request) return
        overlayView?.let { view -> runCatching { windowManager.removeView(view) } }
        overlayView = null
        activeRequest = null
        scope.launch {
            delay(300L)
            val bitmap = captureScreen()
            if (bitmap == null) {
                Toast.makeText(
                    service,
                    "截图失败，请确认无障碍截图或设备内 ADB 可用",
                    Toast.LENGTH_LONG
                ).show()
                show(request.caseId, request.stepId, request.action, request.threshold)
                return@launch
            }
            val prepared = boundScreenBitmap(bitmap)
            val token = runCatching {
                withContext(Dispatchers.IO) { ImageTemplateCaptureFiles.write(service, prepared) }
            }.getOrNull()
            if (prepared !== bitmap && !prepared.isRecycled) prepared.recycle()
            if (!bitmap.isRecycled) bitmap.recycle()
            if (token == null) {
                Toast.makeText(service, "保存截图失败", Toast.LENGTH_LONG).show()
                show(request.caseId, request.stepId, request.action, request.threshold)
                return@launch
            }
            service.startActivity(
                Intent(service, ImageTemplateEditorActivity::class.java).apply {
                    putExtra(ImageTemplateEditorActivity.EXTRA_CAPTURE_TOKEN, token)
                    putExtra(ImageTemplateEditorActivity.EXTRA_CASE_ID, request.caseId)
                    request.stepId?.let { putExtra(ImageTemplateEditorActivity.EXTRA_STEP_ID, it) }
                    putExtra(ImageTemplateEditorActivity.EXTRA_ACTION, request.action.toolName)
                    putExtra(ImageTemplateEditorActivity.EXTRA_THRESHOLD, request.threshold)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
        }
    }

    private suspend fun captureScreen(): Bitmap? {
        repeat(3) { attempt ->
            val bitmap = runCatching { service.takeScreenshotAsync() }.getOrNull()
            if (bitmap != null) return bitmap
            if (attempt < 2) delay(500L)
        }
        if (adbFallbackExecutor.isAvailable) {
            val bytes = adbFallbackExecutor.takeScreenshot()
            if (bytes != null) return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
        return null
    }

    private fun boundScreenBitmap(bitmap: Bitmap): Bitmap {
        val pixels = bitmap.width.toLong() * bitmap.height
        if (pixels <= ImageTemplateLimits.MAX_SCREEN_PIXELS) return bitmap
        val scale = sqrt(ImageTemplateLimits.MAX_SCREEN_PIXELS.toDouble() / pixels)
        return Bitmap.createScaledBitmap(
            bitmap,
            maxOf(1, (bitmap.width * scale).roundToInt()),
            maxOf(1, (bitmap.height * scale).roundToInt()),
            true
        )
    }

    private fun imageButton(icon: Int, description: String): ImageButton = ImageButton(service).apply {
        setImageResource(icon)
        contentDescription = description
        setColorFilter(Color.rgb(21, 101, 192))
        setBackgroundColor(Color.TRANSPARENT)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val padding = (12 * resources.displayMetrics.density).roundToInt()
        setPadding(padding, padding, padding, padding)
    }

    private data class Request(
        val caseId: String,
        val stepId: String?,
        val action: ImageTemplateAction,
        val threshold: Double
    )
}
