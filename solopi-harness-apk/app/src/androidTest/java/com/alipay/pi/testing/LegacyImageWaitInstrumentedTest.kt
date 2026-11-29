package com.alipay.pi.testing

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.skill.ToolCall
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Gson
import dagger.hilt.android.EntryPointAccessors
import java.io.ByteArrayOutputStream
import java.util.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyImageWaitInstrumentedTest {
    @Test fun waitsForCurrentTemplateAndTimesOutForMissingTemplate() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableImageWait") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        delay(1_000)
        val captured = requireNotNull(AccessibilityCoreService.instance?.takeScreenshotAsync())
        val screenshot = requireNotNull(captured.copy(Bitmap.Config.ARGB_8888, false))
        captured.recycle()
        val template = Bitmap.createBitmap(screenshot, 80, 350, 250, 100)
        val noise = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val random = Random(12345)
        noise.setPixels(IntArray(64 * 64) { 0xff000000.toInt() or random.nextInt(0x1000000) }, 0, 64, 0, 0, 64, 64)
        fun encode(bitmap: Bitmap): String = ByteArrayOutputStream().use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
        try {
            val registry = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java).registry()
            val skill = requireNotNull(registry.getSkillById("builtin_phone_automation"))
            fun args(image: String) = JsonObject().apply {
                addProperty("template_base64", image); addProperty("threshold", 0.99); addProperty("timeout_ms", 1000)
                addProperty("source_screen_width", screenshot.width); addProperty("source_screen_height", screenshot.height)
            }
            val legacy = JsonObject().apply {
                addProperty("caseName", "Image wait fixture")
                add("operationLog", JsonObject().apply { add("steps", com.google.gson.JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("stepId", "wait")
                        add("operationMethod", JsonObject().apply {
                            addProperty("actionEnum", "SLEEP_UNTIL"); addProperty("encrypt", false)
                            add("operationParam", JsonObject().apply { addProperty("text", "120001") })
                        })
                        add("operationNode", JsonObject().apply {
                            addProperty("nodeType", "CaptureTree")
                            add("extra", JsonObject().apply {
                                addProperty("captureImage", encode(template))
                                addProperty("originSize", "${screenshot.width},${screenshot.height}")
                            })
                        })
                    })
                }) })
            }
            val converted = SoloPiCaseConverter.convert(legacy.toString())
            assertTrue(converted.error, converted.isSuccess)
            val step = converted.cases.single().steps.single()
            val found = skill.execute(ToolCall("found", step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
            assertFalse(found.content, found.isError)
            assertTrue(JsonParser.parseString(found.content).asJsonObject.get("found").asBoolean)
            val doubled = Bitmap.createScaledBitmap(template, template.width * 2, template.height * 2, false)
            try {
                val resizedArgs = args(encode(doubled)).apply {
                    addProperty("source_screen_width", screenshot.width * 2)
                    addProperty("source_screen_height", screenshot.height * 2)
                    addProperty("legacy_capture_scale", true)
                }
                val resized = skill.execute(ToolCall("resized", "phone_wait_for_image", resizedArgs))
                assertFalse(resized.content, resized.isError)
                assertTrue(resized.content, JsonParser.parseString(resized.content).asJsonObject.get("found").asBoolean)
                // The source width is 501: 0.5x must truncate to 250, not round to 251.
                val odd = Bitmap.createBitmap(doubled.width + 1, doubled.height + 1, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(odd)
                    canvas.drawBitmap(doubled, 0f, 0f, null)
                    canvas.drawBitmap(doubled, Rect(doubled.width - 1, 0, doubled.width, doubled.height),
                        Rect(doubled.width, 0, doubled.width + 1, doubled.height), null)
                    canvas.drawBitmap(odd, Rect(0, doubled.height - 1, odd.width, doubled.height),
                        Rect(0, doubled.height, odd.width, doubled.height + 1), null)
                    val oddArgs = resizedArgs.deepCopy().apply { addProperty("template_base64", encode(odd)) }
                    val oddResult = skill.execute(ToolCall("odd-resized", "phone_wait_for_image", oddArgs))
                    assertFalse(oddResult.content, oddResult.isError)
                    assertTrue(oddResult.content, JsonParser.parseString(oddResult.content).asJsonObject.get("found").asBoolean)
                    assertTrue(oddResult.content, JsonParser.parseString(oddResult.content).asJsonObject.getAsJsonObject("template").get("matched_width").asInt in 249..250)
                } finally { odd.recycle() }
            } finally { doubled.recycle() }
            val fractionalBase = Bitmap.createBitmap(screenshot, 80, 350, 240, 96)
            val fractional = Bitmap.createScaledBitmap(fractionalBase, 300, 120, false)
            try {
                val fractionalArgs = args(encode(fractional)).apply {
                    addProperty("source_screen_width", screenshot.width * 5 / 4)
                    addProperty("source_screen_height", screenshot.height * 5 / 4)
                    addProperty("legacy_capture_scale", true)
                    addProperty("threshold", 0.95)
                }
                val result = skill.execute(ToolCall("fractional-resized", "phone_wait_for_image", fractionalArgs))
                assertFalse(result.content, result.isError)
                val parsed = JsonParser.parseString(result.content).asJsonObject
                assertTrue(result.content, parsed.get("found").asBoolean)
                assertTrue(result.content, parsed.getAsJsonObject("template").get("matched_width").asInt in 239..240)
                val rect = parsed.getAsJsonObject("rect")
                assertTrue(result.content, kotlin.math.abs(rect.get("left").asInt - 80) <= 8 &&
                    kotlin.math.abs(rect.get("top").asInt - 350) <= 8)
            } finally { fractional.recycle(); fractionalBase.recycle() }
            val missing = skill.execute(ToolCall("missing", "phone_wait_for_image", args(encode(noise))))
            assertTrue(missing.isError && missing.content.contains("Timed out"))
            val longWait = async { skill.execute(ToolCall("cancel", "phone_wait_for_image", args(encode(noise)).apply {
                remove("timeout_ms"); addProperty("legacy_timeout_ms", 120001)
            })) }
            delay(700)
            assertFalse(longWait.isCompleted)
            longWait.cancelAndJoin()
            val element = skill.execute(ToolCall("element", "phone_reveal_and_wait_for_element", JsonObject().apply {
                addProperty("text", "Scroll item 0"); addProperty("legacy_timeout_ms", 120001)
            }))
            assertFalse(element.content, element.isError)
            assertTrue(element.content, JsonParser.parseString(element.content).asJsonObject.get("success").asBoolean)
            val missingElement = async { skill.execute(ToolCall("element-cancel", "phone_reveal_and_wait_for_element", JsonObject().apply {
                addProperty("text", "No such fixture element"); addProperty("legacy_timeout_ms", 120001)
            })) }
            delay(700)
            assertFalse(missingElement.isCompleted)
            missingElement.cancelAndJoin()
            if (InstrumentationRegistry.getArguments().getString("disposableLongWait") == "1") {
                val started = android.os.SystemClock.elapsedRealtime()
                val timedOut = skill.execute(ToolCall("long-timeout", "phone_wait_for_image", args(encode(noise)).apply {
                    remove("timeout_ms"); addProperty("legacy_timeout_ms", 120001)
                }))
                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                assertTrue("Expected a long timeout, got ${timedOut.content}", timedOut.isError && timedOut.content.contains("Timed out"))
                assertTrue("Wait ended too early: ${elapsed}ms", elapsed >= 120001)
            }
        } finally { template.recycle(); noise.recycle(); screenshot.recycle() }
    }
}
