package com.alipay.pi.data.repository

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.data.model.ModelConfig
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import com.alipay.pi.ui.chat.StreamEvent
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Uses only generated images. Never logs requests, credentials, or model output. */
@RunWith(AndroidJUnit4::class)
class ToolImageVisionInstrumentedTest {
    @Test fun toolRoleImageIsUnderstoodByConfiguredModel() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        assumeTrue("Requires isolated debug application", context.packageName == "com.alipay.pi.isolated" &&
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        assumeTrue("Live model test must be explicitly requested",
            InstrumentationRegistry.getArguments().getString("visionLiveTest") == "true")
        val gson = Gson()
        val config = ConfigRepository(context, gson).configFlow.first()
        val client = OkHttpClient.Builder().callTimeout(90, TimeUnit.SECONDS).build()
        val repository = ChatRepository(client, gson, AttachmentStorage(context))
        try {
            val random = SecureRandom()
            var passed = 0
            repeat(3) { index ->
                val shape = SyntheticShape(random.nextInt(3), random.nextInt(4), random.nextInt(4))
                val response = querySafely(repository, config, toolMessages(shape), context)
                val matches = response.status == "COMPLETE" && response.text.trim().uppercase(Locale.ROOT) == shape.expected
                if (matches) passed++
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("vision_stage", "TOOL_IMAGE_${index + 1}")
                    putBoolean("vision_match", matches)
                    putString("vision_result", response.status)
                })
            }
            val negative = querySafely(repository, config, toolMessages(null), context)
            val blankPassed = negative.status == "COMPLETE" && negative.text.trim().equals("UNKNOWN", ignoreCase = true)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("vision_stage", "BLANK_IMAGE_CONTROL")
                putBoolean("vision_match", blankPassed)
                putString("vision_result", negative.status)
            })
            assertEquals("All independently generated tool images must be read exactly", 3, passed)
            assertEquals("The model must report UNKNOWN for the blank image", true, blankPassed)
        } finally {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private data class Observation(val text: String, val status: String)

    private suspend fun querySafely(repository: ChatRepository, config: ModelConfig,
                                    messages: List<ChatMessage>, context: android.content.Context): Observation = try {
        withTimeoutOrNull(100_000) { query(repository, config, messages, context) } ?: Observation("", "TIMEOUT")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Observation("", "EXCEPTION")
    }

    private suspend fun query(
        repository: ChatRepository,
        config: ModelConfig,
        messages: List<ChatMessage>,
        context: android.content.Context,
    ): Observation {
        val prepared = ToolScreenshotBudgeter(context).prepare(messages, 131072)
        val response = StringBuilder()
        var completed = false
        var failure: String? = null
        var finishStatus = "NO_FINISH"
        repository.streamChatWithTools(config.copy(temperature = 0f), prepared, null, strict = true)
            .collect { event ->
                when (event) {
                    is StreamEvent.Content -> response.append(event.text)
                    is StreamEvent.Done -> {
                        completed = event.reason == null || event.reason == "stop"
                        finishStatus = when (event.reason) {
                            null, "stop" -> "COMPLETE"
                            "length" -> "LENGTH"
                            "content_filter" -> "CONTENT_FILTER"
                            "tool_calls" -> "TOOL_CALLS"
                            else -> "OTHER_FINISH"
                        }
                    }
                    is StreamEvent.Error -> failure = when {
                        event.message.matches(Regex("HTTP [0-9]{3}")) -> event.message
                        else -> "STREAM_ERROR"
                    }
                    is StreamEvent.ToolCallDelta -> failure = "UNEXPECTED_TOOL_CALL"
                }
            }
        return Observation(response.toString(), failure ?: if (completed) "COMPLETE" else finishStatus)
    }

    private fun toolMessages(shape: SyntheticShape?): List<ChatMessage> {
        val toolId = "synthetic_screenshot"
        val attachment = syntheticImage(shape)
        return listOf(
            ChatMessage("user", "Identify the single colored shape in the screenshot. Reply with exactly COLOR SHAPE POSITION, using RED/BLUE/GREEN/YELLOW, CIRCLE/SQUARE/TRIANGLE, and TOP_LEFT/TOP_RIGHT/BOTTOM_LEFT/BOTTOM_RIGHT. Reply UNKNOWN if there is no colored shape or no image is visible."),
            ChatMessage("assistant", "", toolCalls = listOf(OpenAIToolCallMsg(
                toolId, "function", OpenAIFunctionCall("secondary_screenshot", "{}")
            ))),
            ChatMessage("tool", """[secondary_screenshot] {"success":true,"image_width":720,"image_height":1200,"screen_width":720,"screen_height":1200}""",
                toolCallId = toolId, toolName = "secondary_screenshot", attachments = listOf(attachment)),
        )
    }

    private data class SyntheticShape(val shape: Int, val color: Int, val position: Int) {
        val expected: String get() = listOf(
            listOf("RED", "BLUE", "GREEN", "YELLOW")[color],
            listOf("CIRCLE", "SQUARE", "TRIANGLE")[shape],
            listOf("TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT")[position],
        ).joinToString(" ")
    }

    private fun syntheticImage(shape: SyntheticShape?): MessageAttachment {
        val bitmap = Bitmap.createBitmap(720, 1200, Bitmap.Config.ARGB_8888)
        val bytes = try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            if (shape != null) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = listOf(Color.RED, Color.BLUE, Color.GREEN, Color.YELLOW)[shape.color]
                    style = Paint.Style.FILL
                }
                val x = if (shape.position % 2 == 0) 190f else 530f
                val y = if (shape.position < 2) 300f else 900f
                when (shape.shape) {
                    0 -> canvas.drawCircle(x, y, 100f, paint)
                    1 -> canvas.drawRect(x - 100f, y - 100f, x + 100f, y + 100f, paint)
                    else -> canvas.drawPath(Path().apply {
                        moveTo(x, y - 115f)
                        lineTo(x - 110f, y + 95f)
                        lineTo(x + 110f, y + 95f)
                        close()
                    }, paint)
                }
            }
            ByteArrayOutputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                stream.toByteArray()
            }
        } finally { bitmap.recycle() }
        return MessageAttachment("image", "", "image/png", fileSize = bytes.size.toLong(),
            base64 = "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP))
    }
}
