package com.alipay.pi.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test
import com.google.gson.JsonParser
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import org.junit.Assert.assertTrue

class ToolScreenshotBudgeterTest {
    @Test fun dataUriBudgetUsesActualBase64Expansion() {
        assertEquals(98304, screenshotDataUriBudget(131072))
        assertEquals(6144, screenshotDataUriBudget(8192))
        assertEquals(23L, encodedDataUriLength(0))
        assertEquals(27L, encodedDataUriLength(1))
        assertEquals(27L, encodedDataUriLength(3))
        assertEquals(31L, encodedDataUriLength(4))
    }

    @Test fun sizingPreservesAspectAndAvoidsUpscaling() {
        assertEquals(540 to 960, scaledSize(1080, 1920, 960))
        assertEquals(200 to 100, scaledSize(200, 100, 960))
        assertEquals(4, imageSampleSize(8000, 4000, 1280))
    }

    @Test fun rewrittenMetadataUsesModelImageSizeAndKeepsScreenSize() {
        val input = """[phone_screenshot] {"width":720,"height":1558,"image_width":720,"image_height":1558,"screen_width":1080,"screen_height":2337}"""
        val rewritten = rewriteScreenshotDimensions(input, 591, 1280)
        val json = JsonParser.parseString(rewritten.removePrefix("[phone_screenshot] ")).asJsonObject
        assertEquals(591, json.get("image_width").asInt)
        assertEquals(1280, json.get("image_height").asInt)
        assertEquals(591, json.get("width").asInt)
        assertEquals(1080, json.get("screen_width").asInt)
        assertEquals(2337, json.get("screen_height").asInt)
    }

    @Test fun secondaryScreenshotKeepsItsPrefixAndUpdatesImageSize() {
        val input = """[secondary_screenshot] {"image_width":720,"image_height":1600,"screen_width":1080,"screen_height":2400,"crop_id":"token","crop_left":20,"crop_top":100,"crop_right":920,"crop_bottom":2100,"input_method_bounds_status":"observed","input_method_bounds":[[0,1500,1080,2400]]}"""
        val rewritten = rewriteScreenshotDimensions(input, 576, 1280)
        val json = JsonParser.parseString(rewritten.removePrefix("[secondary_screenshot] ")).asJsonObject
        assertEquals(576, json.get("image_width").asInt)
        assertEquals(1280, json.get("image_height").asInt)
        assertEquals(1080, json.get("screen_width").asInt)
        assertEquals(2400, json.get("screen_height").asInt)
        assertEquals("token", json.get("crop_id").asString)
        assertEquals(20, json.get("crop_left").asInt)
        assertEquals(2100, json.get("crop_bottom").asInt)
        assertEquals(listOf(0, 1500, 1080, 2400), json.getAsJsonArray("input_method_bounds")[0].asJsonArray.map { it.asInt })
    }

    @Test fun expiredCropImagesAreRemovedFromApiHistoryAcrossSessions() {
        val old = ChatMessage(role = "tool", content = """[secondary_screenshot] {"crop_id":"old","message":"[screenshot]"}""",
            toolCallId = "one", toolName = "secondary_screenshot",
            attachments = listOf(MessageAttachment("image", "/old", "image/png")))
        val current = old.copy(toolCallId = "two", content = old.content.replace("old", "current"))
        val sanitized = removeExpiredCropObservations(listOf(old, current), "current")
        assertTrue(sanitized.hadExpiredCrop)
        assertTrue(sanitized.messages[0].attachments.orEmpty().isEmpty())
        assertTrue(!sanitized.messages[0].content.contains("crop_id"))
        assertEquals(current, sanitized.messages[1])
        val nextSession = removeExpiredCropObservations(listOf(current), null)
        assertTrue(nextSession.hadExpiredCrop)
        assertTrue(nextSession.messages.single().attachments.orEmpty().isEmpty())
    }
}
