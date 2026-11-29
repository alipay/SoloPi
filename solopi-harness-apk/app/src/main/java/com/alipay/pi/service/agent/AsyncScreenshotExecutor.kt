package com.alipay.pi.service.agent

import android.graphics.Bitmap
import android.util.Log
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.ScreenCaptureService
import com.alipay.pi.service.accessibility.ShellExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Executes screenshot capture on an independent coroutine scope,
 * publishing results to a [StateFlow] that the main agent loop can
 * read asynchronously without blocking.
 *
 * Design goals:
 * - Screenshot capture (especially base64 encoding of large images)
 *   runs on [Dispatchers.IO], never blocking the main agent loop.
 * - If screenshot fails, the main logic is not affected — it simply
 *   receives a failure result through the flow.
 * - Supports a timeout so the agent loop doesn't wait indefinitely.
 */
class AsyncScreenshotExecutor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val screenCaptureService = ScreenCaptureService()

    companion object {
        private const val TAG = "AsyncScreenshotExecutor"
        private const val SCREENSHOT_QUALITY = 50
        private const val SCREENSHOT_TIMEOUT_MS = 15_000L
        private const val ACCESSIBILITY_RETRY_DELAY_MS = 750L
    }

    /**
     * Request an asynchronous screenshot. The result will be published to
     * [AgentExecutionService.screenshotResultFlow] when ready.
     *
     * Returns immediately; the caller should collect the flow.
     */
    fun requestScreenshot() {
        // Clear previous result
        AgentExecutionService.clearScreenshotResult()

        scope.launch {
            try {
                val result = captureScreenshotInternal()
                AgentExecutionService.publishScreenshotResult(result)
                Log.d(TAG, "Screenshot result published: success=${result.success}, method=${result.method}")
            } catch (e: Exception) {
                Log.e(TAG, "Screenshot capture failed", e)
                AgentExecutionService.publishScreenshotResult(
                    ScreenshotResult(
                        success = false,
                        base64DataUri = null,
                        method = "async_error",
                        error = e.message ?: "Unknown error"
                    )
                )
            }
        }
    }

    /**
     * Suspend function that requests a screenshot and waits for the result
     * with a timeout. This is the bridge between the async executor and
     * the synchronous agent loop.
     *
     * @return The screenshot result, or a timeout failure if the capture
     *         takes longer than [SCREENSHOT_TIMEOUT_MS].
     */
    suspend fun requestScreenshotAndWait(): ScreenshotResult {
        // Clear previous result
        AgentExecutionService.clearScreenshotResult()

        // Launch capture on independent scope
        scope.launch {
            try {
                val result = captureScreenshotInternal()
                AgentExecutionService.publishScreenshotResult(result)
            } catch (e: Exception) {
                AgentExecutionService.publishScreenshotResult(
                    ScreenshotResult(
                        success = false,
                        base64DataUri = null,
                        method = "async_error",
                        error = e.message ?: "Unknown error"
                    )
                )
            }
        }

        // Poll for result with timeout
        val startTime = System.currentTimeMillis()
        while (System.currentTimeMillis() - startTime < SCREENSHOT_TIMEOUT_MS) {
            val current = AgentExecutionService.screenshotResultFlow.value
            if (current != null) return current
            delay(50) // Poll interval
        }

        // Timeout
        return ScreenshotResult(
            success = false,
            base64DataUri = null,
            method = "async_timeout",
            error = "Screenshot capture timed out after ${SCREENSHOT_TIMEOUT_MS}ms"
        )
    }

    /**
     * Internal screenshot capture logic — accessibility-first, shell-fallback.
     * Runs entirely on [Dispatchers.IO].
     */
    private suspend fun captureScreenshotInternal(): ScreenshotResult {
        // Path 1: Accessibility API
        if (AccessibilityCoreService.isRunning()) {
            try {
                var bitmap: Bitmap? = screenCaptureService.captureScreenshot()
                repeat(2) {
                    if (bitmap != null) return@repeat
                    // Android reports ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT when evidence
                    // capture and an explicit screenshot step run back-to-back.
                    delay(ACCESSIBILITY_RETRY_DELAY_MS)
                    bitmap = screenCaptureService.captureScreenshot()
                }
                if (bitmap != null) {
                    val scaledBitmap = ScreenCaptureService.scaleScreenshotForLlm(bitmap)
                    try {
                        val base64 = screenCaptureService.bitmapToBase64Jpeg(scaledBitmap, SCREENSHOT_QUALITY)
                        return ScreenshotResult(
                            success = true,
                            base64DataUri = "data:image/jpeg;base64,$base64",
                            method = "accessibility"
                        )
                    } finally {
                        if (scaledBitmap !== bitmap) scaledBitmap.recycle()
                    }
                }
                Log.w(TAG, "Accessibility screenshot returned null, falling back to shell")
            } catch (e: Exception) {
                Log.w(TAG, "Accessibility screenshot failed, falling back to shell", e)
            }
        }

        // Path 2: Shell fallback
        val shellResult = ShellExecutor.takeScreenshot()
        return try {
            val json = com.google.gson.JsonParser.parseString(shellResult).asJsonObject
            val success = json.get("success")?.asBoolean ?: false
            val message = json.get("message")?.asString
            val method = json.get("method")?.asString ?: "shell"
            ScreenshotResult(
                success = success,
                base64DataUri = if (success) message else null,
                method = method,
                error = if (!success) message else null
            )
        } catch (e: Exception) {
            ScreenshotResult(
                success = false,
                base64DataUri = null,
                method = "shell",
                error = "Failed to parse shell screenshot result: ${e.message}"
            )
        }
    }
}
