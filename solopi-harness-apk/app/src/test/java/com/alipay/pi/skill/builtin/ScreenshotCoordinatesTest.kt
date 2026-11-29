package com.alipay.pi.skill.builtin

import com.google.gson.JsonParser
import com.google.gson.JsonObject
import com.alipay.pi.service.display.SecondaryCropObservationStore
import com.alipay.pi.service.display.SecondaryCropRect
import com.alipay.pi.service.display.SecondaryObservationKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotCoordinatesTest {
    @Test fun keyboardBoundsDistinguishInvisibleFromUnavailable() {
        val observed = JsonObject()
        addKeyboardBounds(observed, listOf(listOf(0, 1500, 1080, 2400)))
        assertEquals("observed", observed.get("input_method_bounds_status").asString)
        assertEquals(listOf(0, 1500, 1080, 2400), observed.getAsJsonArray("input_method_bounds")[0].asJsonArray.map { it.asInt })
        val hidden = JsonObject()
        addKeyboardBounds(hidden, emptyList())
        assertEquals("observed", hidden.get("input_method_bounds_status").asString)
        assertEquals(0, hidden.getAsJsonArray("input_method_bounds").size())
        val unavailable = JsonObject()
        addKeyboardBounds(unavailable, null)
        assertEquals("unavailable", unavailable.get("input_method_bounds_status").asString)
        assertFalse(unavailable.has("input_method_bounds"))
    }
    private fun args(json: String) = JsonParser.parseString(json).asJsonObject

    @Test fun acceptsIntegralGsonNumbersButRejectsFractionalStringAndOverflow() {
        assertEquals(540 to 800, mapScreenshotPoint(args("""{"x":540.0,"y":8e2}"""), 1080, 1920))
        for (bad in listOf("540.1", "\"540\"", "2147483648")) {
            assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args("""{"x":$bad,"y":1}"""), 1080, 1920) }
        }
    }

    @Test fun mapsResizedScreenshotAndKeepsRawCoordinates() {
        assertEquals(540 to 1168, mapScreenshotPoint(args("""{"x":360,"y":779,"image_width":720,"image_height":1558,"screen_width":1080,"screen_height":2337}"""), 1080, 2337))
        assertEquals(360 to 779, mapScreenshotPoint(args("""{"x":360,"y":779}"""), 1080, 2337))
        assertEquals(1078 to 2335, mapScreenshotPoint(args("""{"x":719,"y":1557,"image_width":720,"image_height":1558,"screen_width":1080,"screen_height":2337}"""), 1080, 2337))
    }

    @Test fun rejectsIncompleteOutOfBoundsAndChangedScreen() {
        val base = """{"x":360,"y":779,"image_width":720,"image_height":1558,"screen_width":1080,"screen_height":2337}"""
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args("""{"x":1,"y":2,"image_width":720}"""), 1080, 2337) }
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(base), 2337, 1080) }
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(base.replace("\"x\":360", "\"x\":720")), 1080, 2337) }
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(base.replace("1558", "1000")), 1080, 2337) }
    }

    @Test fun rejectsScreenCoordinatesMixedWithScreenshotDimensions() {
        val mixed = args("""{"x":432,"y":2250,"image_width":720,"image_height":1600,"screen_width":1080,"screen_height":2400}""")
        val error = assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(mixed, 1080, 2400) }
        assertEquals("Point is outside screenshot", error.message)
        val message = clickCoordinateError(error)
        assertTrue(message.contains("Click was not performed"))
        assertTrue(message.contains("0 <= x < 720, 0 <= y < 1600"))
        assertTrue(message.contains("for OCR screen coordinates omit all four screenshot dimension parameters"))
        assertTrue(message.contains("from the same screenshot"))
        assertTrue(message.contains("If the source is unclear, observe again; do not guess"))
        assertEquals(432 to 2250, mapScreenshotPoint(args("""{"x":432,"y":2250}"""), 1080, 2400))
        assertEquals(432 to 2250, mapScreenshotPoint(args("""{"x":288,"y":1500,"image_width":720,"image_height":1600,"screen_width":1080,"screen_height":2400}"""), 1080, 2400))
    }

    @Test fun clickErrorsForOtherInvalidCoordinatesRemainUnchanged() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            mapScreenshotPoint(args("""{"x":1,"y":2,"image_width":720}"""), 1080, 2400)
        }
        assertEquals(error.message, clickCoordinateError(error))
    }

    @Test fun cropCoordinatesRequireMatchingSourceAndMapIntoOriginalScreen() {
        val store = SecondaryCropObservationStore { 1L }
        val crop = store.register(4, 1000, 2000, SecondaryCropRect(100, 1200, 900, 1600), 400, 200, 0, "window", List(32) { 0 })
        val json = """{"x":399,"y":199,"image_width":400,"image_height":200,"screen_width":1000,"screen_height":2000,"crop_id":"${crop.id}","crop_left":100,"crop_top":1200,"crop_right":900,"crop_bottom":1600}"""
        assertEquals(898 to 1598, mapScreenshotPoint(args(json), 1000, 2000, 4, crop))
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(json), 1000, 2000, 5, crop) }
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(json.replace("\"crop_top\":1200", "\"crop_top\":1201")), 1000, 2000, 4, crop) }
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(json.replace("\"x\":399", "\"x\":400")), 1000, 2000, 4, crop) }
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(json), 1000, 2000, 4, null, true) }
    }

    @Test fun cropCannotBeMisinterpretedAsFullScreenEvenAfterExpiry() {
        var now = 1L
        val store = SecondaryCropObservationStore { now }
        val crop = store.register(4, 1000, 2000, SecondaryCropRect(0, 0, 500, 1000), 500, 1000, 0, "window", List(32) { 0 })
        val missing = args("""{"x":50,"y":50,"image_width":500,"image_height":1000,"screen_width":1000,"screen_height":2000}""")
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(missing, 1000, 2000, 4, crop, store.hasCrop()) }
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args("""{"x":50,"y":50}"""), 1000, 2000, 4, crop, store.hasCrop()) }
        now += 121_000_000_000L
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(missing, 1000, 2000, 4, store.current(), store.hasCrop()) }
        store.clear()
        assertEquals(100 to 100, mapScreenshotPoint(missing, 1000, 2000, 4, store.current(), store.hasCrop()))
        assertTrue(!store.updateImageSize(crop.id, 250, 500))
    }

    @Test fun compressedCropDimensionsMustMatchTheLatestRegisteredImage() {
        val store = SecondaryCropObservationStore { 1L }
        val crop = store.register(4, 1000, 2000, SecondaryCropRect(100, 1200, 900, 1600), 800, 400, 0, "window", List(32) { 0 })
        assertTrue(store.updateImageSize(crop.id, 400, 200))
        val json = """{"x":200,"y":100,"image_width":400,"image_height":200,"screen_width":1000,"screen_height":2000,"crop_id":"${crop.id}","crop_left":100,"crop_top":1200,"crop_right":900,"crop_bottom":1600}"""
        assertEquals(500 to 1400, mapScreenshotPoint(args(json), 1000, 2000, 4, store.current()))
        assertThrows(IllegalArgumentException::class.java) { mapScreenshotPoint(args(json.replace("\"image_width\":400", "\"image_width\":800")), 1000, 2000, 4, store.current()) }
    }

    @Test fun sourceTokensCannotReviveOldCropsAcrossObservationsOrActions() {
        var now = 1L
        val store = SecondaryCropObservationStore { now }
        assertTrue(store.registerSource(SecondaryObservationKind.OCR) != null)
        val crop = store.register(4, 1000, 2000, SecondaryCropRect(0, 0, 500, 1000), 500, 1000, 0, "window", List(32) { 0 })
        assertTrue(store.sourceMatches(crop.id, SecondaryObservationKind.CROP))
        assertTrue(store.isCurrentCrop(crop))
        val ocr = store.registerSource(SecondaryObservationKind.OCR)
        assertTrue(store.requiresSource())
        assertTrue(!store.sourceMatches(crop.id, SecondaryObservationKind.CROP))
        assertTrue(store.sourceMatches(ocr, SecondaryObservationKind.OCR))
        assertTrue(!store.sourceMatches(ocr, SecondaryObservationKind.FULL_SCREEN))
        val full = store.registerSource(SecondaryObservationKind.FULL_SCREEN)
        assertTrue(!store.sourceMatches(ocr, SecondaryObservationKind.OCR))
        assertTrue(store.sourceMatches(full, SecondaryObservationKind.FULL_SCREEN))
        now += 121_000_000_000L
        assertTrue(!store.sourceMatches(full, SecondaryObservationKind.FULL_SCREEN))
        store.invalidate()
        assertTrue(store.requiresSource())
        assertTrue(!store.sourceMatches(full, SecondaryObservationKind.FULL_SCREEN))
    }

    @Test fun cropTokenExpiresDuringVerificationAndCannotBeRevived() {
        var now = 1L
        val store = SecondaryCropObservationStore { now }
        val crop = store.register(4, 1000, 2000, SecondaryCropRect(0, 0, 500, 1000), 500, 1000, 0, "window", List(32) { 0 })
        now += 119_000_000_000L
        assertTrue(store.isCurrentCrop(crop))
        now += 2_000_000_000L
        assertTrue(!store.isCurrentCrop(crop))
        val later = SecondaryCropObservationStore { now }
        later.markHistoricalCrop()
        assertTrue(later.requiresSource())
        assertTrue(!later.sourceMatches(crop.id, SecondaryObservationKind.CROP))
    }

    @Test fun firstObservationRemainsUsableWhenHistoricalCropIsDetectedLater() {
        for (kind in listOf(SecondaryObservationKind.OCR, SecondaryObservationKind.FULL_SCREEN)) {
            var now = 1L
            val store = SecondaryCropObservationStore { now }
            val firstObservation = store.registerSource(kind)
            assertTrue(firstObservation != null)
            assertTrue(!store.requiresSource())
            // History is sanitized after the first tool result has already been produced.
            store.markHistoricalCrop()
            assertTrue(store.requiresSource())
            assertTrue(store.sourceMatches(firstObservation, kind))
            assertTrue(!store.sourceMatches(firstObservation, SecondaryObservationKind.CROP))
            now += 121_000_000_000L
            assertTrue(!store.sourceMatches(firstObservation, kind))
        }
    }
}
