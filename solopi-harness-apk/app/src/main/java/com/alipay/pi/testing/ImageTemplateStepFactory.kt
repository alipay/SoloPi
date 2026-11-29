package com.alipay.pi.testing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.alipay.pi.data.model.TestStep
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal object ImageTemplateLimits {
    const val MAX_BASE64_CHARS = 512_000
    const val MAX_ENCODED_BYTES = 384 * 1024
    const val MAX_TEMPLATE_PIXELS = 2_000_000L
    const val MAX_SCREEN_PIXELS = 16_000_000L
}

internal enum class ImageTemplateAction(val toolName: String) {
    CLICK("phone_click_image"),
    ASSERT("phone_assert_image"),
    FIND("phone_find_image");

    companion object {
        fun fromToolName(toolName: String?): ImageTemplateAction? =
            entries.firstOrNull { it.toolName == toolName }
    }
}

internal data class PixelRegion(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal data class DisplayImageBounds(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)

internal data class NormalizedImageSelection(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun toPixelRegion(imageWidth: Int, imageHeight: Int): PixelRegion {
        require(imageWidth > 0 && imageHeight > 0) { "Image dimensions must be positive" }
        val normalized = fromPoints(left, top, right, bottom)
        val pixelLeft = floor(normalized.left * imageWidth).toInt().coerceIn(0, imageWidth - 1)
        val pixelTop = floor(normalized.top * imageHeight).toInt().coerceIn(0, imageHeight - 1)
        val pixelRight = ceil(normalized.right * imageWidth).toInt().coerceIn(pixelLeft + 1, imageWidth)
        val pixelBottom = ceil(normalized.bottom * imageHeight).toInt().coerceIn(pixelTop + 1, imageHeight)
        return PixelRegion(pixelLeft, pixelTop, pixelRight, pixelBottom)
    }

    companion object {
        val DEFAULT = NormalizedImageSelection(0.25f, 0.35f, 0.75f, 0.65f)

        fun fromPoints(x1: Float, y1: Float, x2: Float, y2: Float): NormalizedImageSelection =
            NormalizedImageSelection(
                left = minOf(x1, x2).coerceIn(0f, 1f),
                top = minOf(y1, y2).coerceIn(0f, 1f),
                right = maxOf(x1, x2).coerceIn(0f, 1f),
                bottom = maxOf(y1, y2).coerceIn(0f, 1f)
            )
    }
}

internal object ImageTemplateGeometry {
    fun fitBounds(
        viewportWidth: Int,
        viewportHeight: Int,
        imageWidth: Int,
        imageHeight: Int
    ): DisplayImageBounds {
        require(viewportWidth > 0 && viewportHeight > 0 && imageWidth > 0 && imageHeight > 0) {
            "Viewport and image dimensions must be positive"
        }
        val scale = minOf(
            viewportWidth.toFloat() / imageWidth,
            viewportHeight.toFloat() / imageHeight
        )
        val width = imageWidth * scale
        val height = imageHeight * scale
        return DisplayImageBounds(
            left = (viewportWidth - width) / 2f,
            top = (viewportHeight - height) / 2f,
            width = width,
            height = height
        )
    }

    fun pointToNormalized(
        x: Float,
        y: Float,
        viewportWidth: Int,
        viewportHeight: Int,
        imageWidth: Int,
        imageHeight: Int
    ): Pair<Float, Float> {
        val bounds = fitBounds(viewportWidth, viewportHeight, imageWidth, imageHeight)
        return Pair(
            ((x - bounds.left) / bounds.width).coerceIn(0f, 1f),
            ((y - bounds.top) / bounds.height).coerceIn(0f, 1f)
        )
    }
}

internal data class EncodedImageTemplate(
    val base64: String,
    val templateWidth: Int,
    val templateHeight: Int,
    val sourceScreenWidth: Int,
    val sourceScreenHeight: Int,
    val mimeType: String,
    val sourceRegion: PixelRegion? = null
)

internal object ImageTemplateStepFactory {
    const val DEFAULT_THRESHOLD = 0.95

    fun createStep(
        action: ImageTemplateAction,
        template: EncodedImageTemplate,
        threshold: Double,
        existing: TestStep? = null
    ): TestStep {
        require(threshold in 0.5..1.0) { "threshold must be between 0.5 and 1.0" }
        require(template.base64.length <= ImageTemplateLimits.MAX_BASE64_CHARS) {
            "Encoded image template is too large"
        }
        val arguments = linkedMapOf<String, Any?>(
            "template_base64" to template.base64,
            "source_screen_width" to template.sourceScreenWidth,
            "source_screen_height" to template.sourceScreenHeight,
            "threshold" to threshold
        )
        template.sourceRegion?.let { region ->
            arguments["template_origin"] = mapOf(
                "left" to region.left,
                "top" to region.top,
                "right" to region.right,
                "bottom" to region.bottom
            )
        }
        return (existing ?: TestStep(id = UUID.randomUUID().toString(), toolName = action.toolName)).copy(
            toolName = action.toolName,
            arguments = arguments
        )
    }

    fun thresholdFrom(step: TestStep?): Double =
        (step?.arguments?.get("threshold") as? Number)?.toDouble()
            ?.takeIf { it in 0.5..1.0 }
            ?: DEFAULT_THRESHOLD

    fun encode(
        screenshot: Bitmap,
        selection: NormalizedImageSelection
    ): EncodedImageTemplate {
        require(screenshot.width.toLong() * screenshot.height <= ImageTemplateLimits.MAX_SCREEN_PIXELS) {
            "Screenshot exceeds the image template editor limit"
        }
        val region = selection.toPixelRegion(screenshot.width, screenshot.height)
        require(region.width >= 8 && region.height >= 8) { "Selected region must be at least 8x8 pixels" }

        val softwareScreenshot = if (screenshot.config == Bitmap.Config.HARDWARE) {
            screenshot.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            screenshot
        }
        val cropped = Bitmap.createBitmap(
            softwareScreenshot,
            region.left,
            region.top,
            region.width,
            region.height
        )
        try {
            var scale = minOf(
                1.0,
                sqrt(ImageTemplateLimits.MAX_TEMPLATE_PIXELS.toDouble() / (region.width.toLong() * region.height))
            )
            repeat(8) {
                val width = maxOf(8, (region.width * scale).roundToInt())
                val height = maxOf(8, (region.height * scale).roundToInt())
                val candidate = if (width == cropped.width && height == cropped.height) {
                    cropped
                } else {
                    Bitmap.createScaledBitmap(cropped, width, height, true)
                }
                try {
                    val encoded = encodeWithinLimit(candidate)
                    if (encoded != null) {
                        val sourceWidth = maxOf(1, (screenshot.width * scale).roundToInt())
                        val sourceHeight = maxOf(1, (screenshot.height * scale).roundToInt())
                        return EncodedImageTemplate(
                            base64 = Base64.encodeToString(encoded.bytes, Base64.NO_WRAP),
                            templateWidth = width,
                            templateHeight = height,
                            sourceScreenWidth = sourceWidth,
                            sourceScreenHeight = sourceHeight,
                            mimeType = encoded.mimeType,
                            sourceRegion = PixelRegion(
                                left = (region.left * scale).roundToInt(),
                                top = (region.top * scale).roundToInt(),
                                right = (region.right * scale).roundToInt(),
                                bottom = (region.bottom * scale).roundToInt()
                            )
                        )
                    }
                } finally {
                    if (candidate !== cropped) candidate.recycle()
                }
                scale *= 0.78
            }
            error("Selected image cannot be encoded within the template size limit")
        } finally {
            cropped.recycle()
            if (softwareScreenshot !== screenshot) softwareScreenshot.recycle()
        }
    }

    private fun encodeWithinLimit(bitmap: Bitmap): EncodedBytes? {
        encode(bitmap, Bitmap.CompressFormat.PNG, 100)?.let { bytes ->
            if (bytes.size <= ImageTemplateLimits.MAX_ENCODED_BYTES) {
                return EncodedBytes(bytes, "image/png")
            }
        }
        for (quality in listOf(92, 84, 76, 68, 60)) {
            val bytes = encode(bitmap, Bitmap.CompressFormat.JPEG, quality) ?: continue
            if (bytes.size <= ImageTemplateLimits.MAX_ENCODED_BYTES) {
                return EncodedBytes(bytes, "image/jpeg")
            }
        }
        return null
    }

    private fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray? =
        ByteArrayOutputStream().use { output ->
            if (bitmap.compress(format, quality, output)) output.toByteArray() else null
        }

    private data class EncodedBytes(val bytes: ByteArray, val mimeType: String)
}

internal object ImageTemplateCaptureFiles {
    private const val DIRECTORY = "image-template-captures"

    fun write(context: Context, bitmap: Bitmap): String {
        val directory = File(context.cacheDir, DIRECTORY).apply { mkdirs() }
        val token = UUID.randomUUID().toString()
        val destination = File(directory, "$token.png")
        val software = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
        try {
            destination.outputStream().buffered().use { output ->
                check(software.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    "Failed to encode captured screen"
                }
            }
        } finally {
            if (software !== bitmap) software.recycle()
        }
        return token
    }

    fun resolve(context: Context, token: String): File? {
        if (!token.matches(Regex("[0-9a-fA-F-]{36}"))) return null
        val directory = File(context.cacheDir, DIRECTORY)
        val candidate = File(directory, "$token.png")
        return candidate.takeIf { it.isFile && it.canonicalFile.parentFile == directory.canonicalFile }
    }

    fun decode(context: Context, token: String): Bitmap? =
        resolve(context, token)?.let { BitmapFactory.decodeFile(it.absolutePath) }
}
