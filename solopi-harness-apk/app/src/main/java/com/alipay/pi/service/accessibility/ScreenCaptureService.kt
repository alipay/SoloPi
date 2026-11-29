package com.alipay.pi.service.accessibility

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream

/**
 * Service for capturing and processing screenshots via accessibility API.
 * Supports scaling to LLM-friendly dimensions (1000x1000 with letterboxing),
 * JPEG/PNG conversion, and Base64 encoding.
 */
class ScreenCaptureService {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val DEFAULT_MAX_WIDTH = 1080
        private const val DEFAULT_QUALITY = 50
        private const val LLM_TARGET_SIZE = 1000

        /**
         * Scale screenshot to 1000x1000 with aspect ratio preserved and black letterboxing.
         * The model uses [0,1000] normalized coordinates based on this fixed-size image.
         * Properly recycles intermediate bitmaps to avoid memory leaks.
         */
        fun scaleScreenshotForLlm(bitmap: Bitmap): Bitmap {
            // Hardware bitmaps cannot be drawn onto a software Canvas — convert first.
            val src = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { bitmap.recycle() }
            } else {
                bitmap
            }

            val targetSize = LLM_TARGET_SIZE
            val srcWidth = src.width
            val srcHeight = src.height

            val scale = minOf(targetSize.toFloat() / srcWidth, targetSize.toFloat() / srcHeight)
            val scaledWidth = (srcWidth * scale).toInt()
            val scaledHeight = (srcHeight * scale).toInt()

            val scaled = Bitmap.createScaledBitmap(src, scaledWidth, scaledHeight, true)

            // If already exactly target size, return as-is
            if (scaledWidth == targetSize && scaledHeight == targetSize) {
                if (src !== bitmap && src !== scaled) src.recycle()
                return scaled
            }

            // Create 1000x1000 canvas with black background and center the scaled image
            val result = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            canvas.drawColor(Color.BLACK)
            val offsetX = (targetSize - scaledWidth) / 2f
            val offsetY = (targetSize - scaledHeight) / 2f
            canvas.drawBitmap(scaled, offsetX, offsetY, null)

            if (scaled !== src) scaled.recycle()
            if (src !== bitmap) src.recycle()

            return result
        }
    }

    /**
     * Capture a screenshot via accessibility service.
     * Returns null if the service is not running or API level is insufficient.
     */
    suspend fun captureScreenshot(displayId: Int = Display.DEFAULT_DISPLAY): Bitmap? {
        val service = AccessibilityCoreService.instance ?: run {
            Log.w(TAG, "Accessibility service not running")
            return null
        }
        Log.d(TAG, "Taking screenshot via accessibility service...")
        val bitmap = service.takeScreenshotAsync(displayId)
        if (bitmap == null) {
            Log.w(TAG, "takeScreenshotAsync() returned null")
        } else {
            Log.d(TAG, "Screenshot captured: ${bitmap.width}x${bitmap.height}")
        }
        return bitmap
    }

    /**
     * Convert a bitmap to a Base64-encoded JPEG string.
     */
    fun bitmapToBase64Jpeg(
        bitmap: Bitmap,
        quality: Int = DEFAULT_QUALITY,
        maxWidth: Int = DEFAULT_MAX_WIDTH
    ): String {
        val bytes = bitmapToJpegBytes(bitmap, quality, maxWidth) ?: return ""
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /**
     * Convert a bitmap to JPEG byte array.
     */
    fun bitmapToJpegBytes(
        bitmap: Bitmap,
        quality: Int = DEFAULT_QUALITY,
        maxWidth: Int = DEFAULT_MAX_WIDTH
    ): ByteArray? {
        return try {
            val scaled = scaleIfNeeded(bitmap, maxWidth)
            val stream = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), stream)
            stream.toByteArray()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to convert bitmap to JPEG bytes", e)
            null
        }
    }

    /**
     * Convert a bitmap to a Base64-encoded PNG string.
     */
    fun bitmapToBase64Png(
        bitmap: Bitmap,
        maxWidth: Int = DEFAULT_MAX_WIDTH
    ): String {
        val scaled = scaleIfNeeded(bitmap, maxWidth)
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, stream)
        val bytes = stream.toByteArray()
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun scaleIfNeeded(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
        val newHeight = (bitmap.height * ratio).toInt()
        return Bitmap.createScaledBitmap(bitmap, maxWidth, newHeight, true)
    }
}
