package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageTemplateStepFactoryTest {
    @Test
    fun `selection normalizes reverse drag and maps to pixels`() {
        val selection = NormalizedImageSelection.fromPoints(0.8f, 0.7f, 0.2f, 0.1f)

        assertEquals(NormalizedImageSelection(0.2f, 0.1f, 0.8f, 0.7f), selection)
        assertEquals(PixelRegion(20, 20, 80, 140), selection.toPixelRegion(100, 200))
    }

    @Test
    fun `fit geometry accounts for letterboxing`() {
        val bounds = ImageTemplateGeometry.fitBounds(1000, 1000, 1000, 500)
        assertEquals(0f, bounds.left)
        assertEquals(250f, bounds.top)
        assertEquals(1000f, bounds.width)
        assertEquals(500f, bounds.height)

        assertEquals(
            Pair(0.5f, 0f),
            ImageTemplateGeometry.pointToNormalized(500f, 250f, 1000, 1000, 1000, 500)
        )
        assertEquals(
            Pair(1f, 1f),
            ImageTemplateGeometry.pointToNormalized(1200f, 900f, 1000, 1000, 1000, 500)
        )
    }

    @Test
    fun `image step replaces tool arguments and preserves replay controls`() {
        val existing = TestStep(
            id = "step-1",
            toolName = "phone_click_image",
            arguments = mapOf("old" to true),
            waitBeforeMs = 123,
            maxRetries = 2,
            retryDelayMs = 456
        )
        val encoded = EncodedImageTemplate(
            base64 = "AQID",
            templateWidth = 20,
            templateHeight = 10,
            sourceScreenWidth = 200,
            sourceScreenHeight = 100,
            mimeType = "image/png",
            sourceRegion = PixelRegion(50, 25, 150, 75)
        )

        val updated = ImageTemplateStepFactory.createStep(
            ImageTemplateAction.ASSERT,
            encoded,
            threshold = 0.93,
            existing = existing
        )

        assertEquals("step-1", updated.id)
        assertEquals("phone_assert_image", updated.toolName)
        assertEquals("AQID", updated.arguments["template_base64"])
        assertEquals(200, updated.arguments["source_screen_width"])
        assertEquals(100, updated.arguments["source_screen_height"])
        assertEquals(0.93, updated.arguments["threshold"])
        assertEquals(
            mapOf("left" to 50, "top" to 25, "right" to 150, "bottom" to 75),
            updated.arguments["template_origin"]
        )
        assertEquals(123, updated.waitBeforeMs)
        assertEquals(2, updated.maxRetries)
        assertEquals(456, updated.retryDelayMs)
    }

    @Test
    fun `threshold parser rejects values outside tool contract`() {
        assertEquals(
            0.88,
            ImageTemplateStepFactory.thresholdFrom(
                TestStep(toolName = "phone_find_image", arguments = mapOf("threshold" to 0.88))
            ),
            0.0
        )
        assertEquals(
            ImageTemplateStepFactory.DEFAULT_THRESHOLD,
            ImageTemplateStepFactory.thresholdFrom(
                TestStep(toolName = "phone_find_image", arguments = mapOf("threshold" to 0.2))
            ),
            0.0
        )
    }
}
