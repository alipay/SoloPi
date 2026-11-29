package com.alipay.pi.data.repository

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class ToolScreenshotBudgeterInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun compressesLatestToolImageWithoutChangingOriginalOrUserAttachment() = runBlocking {
        val dir = File(context.filesDir, "message_attachments").apply { mkdirs() }
        val file = File.createTempFile("budget_test_", ".png", dir)
        try {
            val bitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
            val row = IntArray(1080)
            for (y in 0 until 1920) {
                for (x in row.indices) row[x] = when {
                    y % 90 in 10..15 && x % 130 < 100 -> 0xff202020.toInt()
                    y % 90 in 28..55 && x % 180 < 140 -> 0xffa0c0d0.toInt()
                    else -> 0xfff8f8f8.toInt()
                }
                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            val before = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
            val original = MessageAttachment("image", file.absolutePath, "image/png", fileSize = file.length())
            val messages = listOf(
                ChatMessage("user", "inspect", attachments = listOf(original)),
                ChatMessage("tool", """[phone_screenshot] {"width":1080,"height":1920,"image_width":1080,"image_height":1920,"screen_width":1080,"screen_height":1920}""",
                    attachments = listOf(original), toolName = "phone_screenshot")
            )
            val result = ToolScreenshotBudgeter(context).prepare(messages, 131072)
            assertEquals(original, result[0].attachments!!.single())
            assertEquals(null, original.base64)
            assertEquals(before, MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList())
            val encoded = result[1].attachments!!.single()
            assertEquals("image/jpeg", encoded.mimeType)
            assertTrue(encoded.base64!!.startsWith("data:image/jpeg;base64,"))
            assertTrue(encoded.base64!!.length <= 96 * 1024)
            val decodedBytes = Base64.decode(encoded.base64!!.substringAfter("base64,"), Base64.DEFAULT)
            assertEquals(decodedBytes.size.toLong(), encoded.fileSize)
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(decodedBytes, 0, decodedBytes.size))
            assertTrue(kotlin.math.abs(decoded.width.toDouble() / decoded.height - 1080.0 / 1920) < 0.01)
            val metadata = JsonParser.parseString(result[1].content.removePrefix("[phone_screenshot] ")).asJsonObject
            assertEquals(decoded.width, metadata.get("image_width").asInt)
            assertEquals(decoded.height, metadata.get("image_height").asInt)
            assertEquals(1080, metadata.get("screen_width").asInt)
            assertEquals(1920, metadata.get("screen_height").asInt)
            assertTrue(messages[1].content.contains("\"image_width\":1080"))
            decoded.recycle()
            val twoImages = messages.toMutableList().apply {
                this[1] = this[1].copy(attachments = listOf(original, original))
            }
            val pair = ToolScreenshotBudgeter(context).prepare(twoImages, 131072)[1].attachments!!
            assertEquals(2, pair.size)
            assertTrue(pair.sumOf { it.base64!!.length } <= 96 * 1024)
        } finally {
            file.delete()
        }
    }

    @Test fun corruptImageAndImpossibleBudgetFailExplicitly() = runBlocking {
        val image = MessageAttachment("image", "", "image/png", base64 = "data:image/png;base64,AA==")
        val messages = listOf(ChatMessage("user", "inspect"), ChatMessage("tool", "image", attachments = listOf(image)))
        assertTrue(runCatching { ToolScreenshotBudgeter(context).prepare(messages, 131072) }.isFailure)
        assertTrue(runCatching { ToolScreenshotBudgeter(context).prepare(messages, 1000) }.isFailure)
        assertEquals(messages, ToolScreenshotBudgeter(context).prepare(messages, 1000, enabled = false))
    }

    @Test fun noisyImageThatCannotFitFailsRatherThanSendingUnreadableImage() = runBlocking {
        val dir = File(context.filesDir, "message_attachments").apply { mkdirs() }
        val file = File.createTempFile("budget_noise_", ".png", dir)
        try {
            val bitmap = Bitmap.createBitmap(540, 960, Bitmap.Config.ARGB_8888)
            val row = IntArray(540)
            var seed = 123456789
            for (y in 0 until 960) {
                for (x in row.indices) {
                    seed = seed * 1664525 + 1013904223
                    row[x] = 0xff000000.toInt() or (seed ushr 8)
                }
                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            val attachment = MessageAttachment("image", file.absolutePath, "image/png", fileSize = file.length())
            val messages = listOf(ChatMessage("user", "inspect"), ChatMessage("tool", "image", attachments = listOf(attachment)))
            val error = runCatching { ToolScreenshotBudgeter(context).prepare(messages, 8192) }.exceptionOrNull()
            assertTrue(error?.message?.contains("CONTEXT_BUDGET_EXCEEDED") == true)
            assertEquals(null, attachment.base64)
        } finally {
            file.delete()
        }
    }
}
