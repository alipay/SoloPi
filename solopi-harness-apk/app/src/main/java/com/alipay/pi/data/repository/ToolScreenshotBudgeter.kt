package com.alipay.pi.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.service.display.DisplayControlContext
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.roundToInt

/** Builds a bounded API-only copy of the latest tool screenshot. */
class ToolScreenshotBudgeter @Inject constructor(@ApplicationContext private val context: Context) {
    suspend fun prepare(messages: List<ChatMessage>, maxInputLength: Int, enabled: Boolean = true): List<ChatMessage> {
        val store = coroutineContext[DisplayControlContext]?.cropObservations
        val sanitized = removeExpiredCropObservations(messages, store?.current()?.id)
        if (sanitized.hadExpiredCrop) store?.markHistoricalCrop()
        val safeMessages = sanitized.messages
        if (!enabled) return safeMessages
        val lastUser = safeMessages.indexOfLast { it.role == "user" }
        val messageIndex = safeMessages.indices.reversed().firstOrNull { index ->
            index > lastUser && safeMessages[index].role == "tool" &&
                safeMessages[index].attachments.orEmpty().any { it.type == "image" }
        } ?: return safeMessages
        val message = safeMessages[messageIndex]
        val attachments = message.attachments.orEmpty()
        val imageCount = attachments.count { it.type == "image" }
        val perImageBudget = screenshotDataUriBudget(maxInputLength) / imageCount
        val compressed = attachments.map { if (it.type == "image") compress(it, perImageBudget) else null }
        val updatedAttachments = attachments.mapIndexed { index, attachment -> compressed[index]?.attachment ?: attachment }
        val image = compressed.filterNotNull().singleOrNull()
        val content = if (message.toolName in setOf("phone_screenshot", "secondary_screenshot") && image != null) {
            rewriteScreenshotDimensions(message.content, image.width, image.height)
        } else message.content
        if (image != null && message.toolName in setOf("phone_screenshot", "secondary_screenshot")) {
            val prefix = listOf("[phone_screenshot] ", "[secondary_screenshot] ").firstOrNull(content::startsWith)
            val id = prefix?.let { runCatching { JsonParser.parseString(content.removePrefix(it)).asJsonObject.get("crop_id")?.asString }.getOrNull() }
            if (id != null) coroutineContext[DisplayControlContext]?.cropObservations?.updateImageSize(id, image.width, image.height)
        }
        return safeMessages.toMutableList().apply {
            this[messageIndex] = message.copy(content = content, attachments = updatedAttachments)
        }
    }

    private data class CompressedImage(val attachment: MessageAttachment, val width: Int, val height: Int)

    private suspend fun compress(attachment: MessageAttachment, budget: Int): CompressedImage = withContext(Dispatchers.IO) {
        require(budget >= MIN_DATA_URI_BYTES) { "CONTEXT_BUDGET_EXCEEDED: 截图预算不足，请提高输入上限。" }
        coroutineContext.ensureActive()
        val input = readImage(attachment)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(input, 0, input.size, options)
        require(options.outWidth > 0 && options.outHeight > 0) { "无法读取工具截图。" }
        val sample = imageSampleSize(options.outWidth, options.outHeight, MAX_DIMENSION)
        val decoded = BitmapFactory.decodeByteArray(input, 0, input.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: error("无法解码工具截图。")
        try {
            for (maxDimension in DIMENSIONS) {
                coroutineContext.ensureActive()
                val (width, height) = scaledSize(decoded.width, decoded.height, maxDimension)
                val bitmap = if (width == decoded.width && height == decoded.height) decoded
                    else Bitmap.createScaledBitmap(decoded, width, height, true)
                try {
                    for (quality in QUALITIES) {
                        coroutineContext.ensureActive()
                        val output = ByteArrayOutputStream()
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) { "无法压缩工具截图。" }
                        val bytes = output.toByteArray()
                        if (encodedDataUriLength(bytes.size) <= budget) {
                            val dataUri = JPEG_PREFIX + Base64.encodeToString(bytes, Base64.NO_WRAP)
                            return@withContext CompressedImage(
                                attachment.copy(mimeType = "image/jpeg", fileSize = bytes.size.toLong(), base64 = dataUri), width, height)
                        }
                    }
                } finally {
                    if (bitmap !== decoded) bitmap.recycle()
                }
            }
            error("CONTEXT_BUDGET_EXCEEDED: 无法在输入预算内保留清晰截图，请提高输入上限。")
        } finally {
            decoded.recycle()
        }
    }

    private fun readImage(attachment: MessageAttachment): ByteArray {
        val existing = attachment.base64
        if (!existing.isNullOrBlank()) {
            val data = existing.substringAfter("base64,", existing)
            require(data.length <= MAX_ENCODED_INPUT) { "工具截图过大。" }
            return Base64.decode(data, Base64.DEFAULT).also { require(it.size <= MAX_INPUT_BYTES) { "工具截图过大。" } }
        }
        val root = File(context.filesDir, "message_attachments").canonicalFile
        val file = File(attachment.uri).canonicalFile
        require(file.path.startsWith(root.path + File.separator) && file.isFile && file.length() in 1..MAX_INPUT_BYTES.toLong()) {
            "工具截图不可用或过大。"
        }
        return file.readBytes().also { require(it.size <= MAX_INPUT_BYTES) { "工具截图过大。" } }
    }

    companion object {
        private const val JPEG_PREFIX = "data:image/jpeg;base64,"
        private const val MAX_INPUT_BYTES = 20 * 1024 * 1024
        private const val MAX_ENCODED_INPUT = ((MAX_INPUT_BYTES + 2) / 3) * 4 + 8
        private const val MAX_DIMENSION = 1280
        private const val MIN_DATA_URI_BYTES = 4096
        private val DIMENSIONS = intArrayOf(1280, 960, 720, 540)
        private val QUALITIES = intArrayOf(85, 70, 55)
    }
}

internal data class SanitizedCropHistory(val messages: List<ChatMessage>, val hadExpiredCrop: Boolean)

/** Remove stale crop images before pruning and API serialization, even if compression is disabled. */
internal fun removeExpiredCropObservations(messages: List<ChatMessage>, activeCropId: String?): SanitizedCropHistory {
    var removed = false
    val sanitized = messages.map { message ->
        val isScreenshot = message.role == "tool" && message.toolName in setOf("phone_screenshot", "secondary_screenshot")
        val cropMarker = isScreenshot && message.content.contains("\"crop_id\"")
        val prefix = listOf("[phone_screenshot] ", "[secondary_screenshot] ").firstOrNull(message.content::startsWith)
        val id = if (cropMarker && prefix != null) runCatching {
            JsonParser.parseString(message.content.removePrefix(prefix)).asJsonObject.get("crop_id")?.asString
        }.getOrNull() else null
        if (cropMarker && (id == null || id != activeCropId)) {
            removed = true
            message.copy(content = "[secondary_screenshot] {\"success\":false,\"message\":\"Previous crop expired; observe again.\"}",
                attachments = message.attachments?.filterNot { it.type == "image" })
        } else message
    }
    return SanitizedCropHistory(sanitized, removed)
}

internal fun rewriteScreenshotDimensions(content: String, width: Int, height: Int): String {
    val prefix = listOf("[phone_screenshot] ", "[secondary_screenshot] ").firstOrNull(content::startsWith)
        ?: return content
    return runCatching {
        val json = JsonParser.parseString(content.removePrefix(prefix)).asJsonObject
        if (!json.has("screen_width") || !json.has("screen_height")) return content
        json.addProperty("width", width)
        json.addProperty("height", height)
        json.addProperty("image_width", width)
        json.addProperty("image_height", height)
        prefix + json.toString()
    }.getOrDefault(content)
}

internal fun screenshotDataUriBudget(maxInputLength: Int): Int =
    ((maxInputLength.coerceAtLeast(0).toLong() * 3L) / 4L).coerceAtMost(96L * 1024).toInt()
internal fun encodedDataUriLength(rawBytes: Int): Long = 23L + ((rawBytes.toLong() + 2L) / 3L) * 4L
internal fun imageSampleSize(width: Int, height: Int, maxDimension: Int): Int {
    var sample = 1
    while (max(width, height) / sample > maxDimension * 2) sample *= 2
    return sample
}
internal fun scaledSize(width: Int, height: Int, maxDimension: Int): Pair<Int, Int> {
    val scale = minOf(1.0, maxDimension.toDouble() / max(width, height))
    return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
}
