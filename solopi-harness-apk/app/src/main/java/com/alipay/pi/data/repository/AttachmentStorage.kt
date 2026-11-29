package com.alipay.pi.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import com.alipay.pi.data.model.MessageAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages attachment storage for chat messages.
 * Stores large files (images, screenshots) on disk rather than in database to avoid
 * SQLiteBlobTooBigException. Database only stores file paths.
 */
@Singleton
class AttachmentStorage @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "AttachmentStorage"
        private const val ATTACHMENTS_DIR = "message_attachments"
        private const val MAX_FILE_SIZE = 20 * 1024 * 1024L // 20MB
        private const val MAX_IMAGE_SIZE_FOR_STORAGE = 2 * 1024 * 1024L // 2MB - compress if larger
        private const val COMPRESS_QUALITY = 85
    }

    private val attachmentsDir: File by lazy {
        File(context.filesDir, ATTACHMENTS_DIR).apply {
            if (!exists()) mkdirs()
        }
    }

    /**
     * Save an image from various sources (base64, URI, Bitmap) to disk storage.
     * Returns a MessageAttachment with file path instead of base64 content.
     */
    suspend fun saveImage(
        source: ImageSource,
        fileName: String? = null,
        mimeType: String? = null
    ): MessageAttachment? = withContext(Dispatchers.IO) {
        try {
            val finalFileName = fileName ?: "img_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg"
            val file = File(attachmentsDir, finalFileName)

            val fileSize = when (source) {
                is ImageSource.Base64 -> {
                    val bytes = processBase64Image(source.data)
                    file.writeBytes(bytes)
                    bytes.size.toLong()
                }
                is ImageSource.Uri -> {
                    val uri = Uri.parse(source.uriString)
                    copyUriToFile(uri, file)
                }
                is ImageSource.Bitmap -> {
                    val bytes = compressBitmap(source.bitmap, COMPRESS_QUALITY)
                    file.writeBytes(bytes)
                    bytes.size.toLong()
                }
            }

            // Create attachment with file path, not base64 content
            MessageAttachment(
                type = "image",
                uri = file.absolutePath,  // Store file path instead of base64
                mimeType = mimeType ?: "image/jpeg",
                fileName = finalFileName,
                fileSize = fileSize,
                base64 = null  // No longer store base64 in database
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save image", e)
            null
        }
    }

    /**
     * Load an image file as base64 data URI for API transmission.
     * This generates base64 on-the-fly only when needed for API calls.
     */
    suspend fun loadImageAsBase64(attachment: MessageAttachment): String? = withContext(Dispatchers.IO) {
        try {
            val filePath = attachment.uri
            if (!filePath.startsWith("/")) {
                // Legacy base64 data (old format)
                return@withContext attachment.base64
            }

            val file = File(filePath)
            if (!file.exists()) {
                Log.w(TAG, "Image file not found: $filePath")
                return@withContext null
            }

            val bytes = file.readBytes()
            val mimeType = attachment.mimeType ?: "image/jpeg"
            val base64String = Base64.encodeToString(bytes, Base64.NO_WRAP)
            "data:$mimeType;base64,$base64String"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load image as base64", e)
            null
        }
    }

    /**
     * Delete an attachment file from disk.
     */
    fun deleteAttachment(attachment: MessageAttachment): Boolean {
        return try {
            val filePath = attachment.uri
            if (filePath.startsWith("/")) {
                val file = File(filePath)
                if (file.exists()) file.delete()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete attachment", e)
            false
        }
    }

    /**
     * Check if attachment file exists on disk.
     */
    fun attachmentExists(attachment: MessageAttachment): Boolean {
        val filePath = attachment.uri
        return if (filePath.startsWith("/")) {
            File(filePath).exists()
        } else {
            // Legacy base64 format - no file storage
            false
        }
    }

    /**
     * Clean up attachments for a deleted conversation.
     */
    fun cleanupConversationAttachments(conversationId: String) {
        val dir = File(attachmentsDir, conversationId)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
    }

    /**
     * Get bitmap from attachment (for display in UI).
     */
    suspend fun loadBitmap(attachment: MessageAttachment): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val filePath = attachment.uri
            when {
                filePath.startsWith("/") -> {
                    // File path stored
                    BitmapFactory.decodeFile(filePath)
                }
                filePath.startsWith("content://") -> {
                    // Legacy content URI
                    context.contentResolver.openInputStream(Uri.parse(filePath))?.use {
                        BitmapFactory.decodeStream(it)
                    }
                }
                attachment.base64 != null -> {
                    // Legacy base64 data
                    val bytes = Base64.decode(attachment.base64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
                else -> null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load bitmap", e)
            null
        }
    }

    private fun copyUriToFile(uri: Uri, destFile: File): Long {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val mimeType = context.contentResolver.getType(uri) ?: "image/jpeg"
            val shouldCompress = mimeType.startsWith("image/")

            if (shouldCompress) {
                // Read and potentially compress the image
                val bytes = input.readBytes()
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: return 0L

                val compressedBytes = compressBitmap(bitmap, COMPRESS_QUALITY)
                destFile.writeBytes(compressedBytes)
                return compressedBytes.size.toLong()
            } else {
                // Copy as-is for documents
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
                return destFile.length()
            }
        }
        return 0L
    }

    private fun processBase64Image(base64Data: String): ByteArray {
        val cleanBase64 = base64Data.substringAfter("base64,", base64Data)
        return Base64.decode(cleanBase64, Base64.DEFAULT)
    }

    private fun compressBitmap(bitmap: Bitmap, quality: Int): ByteArray {
        val outputStream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, outputStream)
        return outputStream.toByteArray()
    }

    sealed class ImageSource {
        data class Base64(val data: String) : ImageSource()
        data class Uri(val uriString: String) : ImageSource()
        data class Bitmap(val bitmap: android.graphics.Bitmap) : ImageSource()
    }
}
