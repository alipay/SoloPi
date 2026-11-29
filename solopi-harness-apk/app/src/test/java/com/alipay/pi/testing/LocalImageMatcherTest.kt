package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class LocalImageMatcherTest {
    @Test fun alternateThresholdTracksPrimaryShapeQuality() {
        assertEquals(0.869, LocalImageMatcher.alternativeForegroundThreshold(0.909), 0.00001)
        assertEquals(0.903, LocalImageMatcher.alternativeForegroundThreshold(0.943), 0.00001)
    }
    @Test fun foregroundOverlapDistinguishesSimilarTextDespiteBackgroundColor() {
        val glyphs = (0 until 3).flatMap { glyph ->
            (3..12).flatMap { y -> (0..3).map { x -> (5 + glyph * 12 + x) to y } }
        }
        val template = image(50, 20, 0xfff1ecf6.toInt()).withPixels(glyphs, 0xff777777.toInt())
        val correct = image(50, 20, 0xfffafafa.toInt()).withPixels(glyphs, 0xff777777.toInt())
        val altered = image(50, 20, 0xfffafafa.toInt()).withPixels(glyphs.dropLast(40), 0xff777777.toInt())
        val source = image(110, 30, 0xfffafafa.toInt()).withPatch(correct, 0, 0).withPatch(altered, 55, 0)
        assertEquals(1.0, LocalImageMatcher.foregroundOverlap(source, template, 0, 0)!!, 0.0)
        assertTrue(LocalImageMatcher.foregroundOverlap(source, template, 55, 0)!! < 0.9)
        assertNull(LocalImageMatcher.foregroundOverlap(source, image(50, 20, 0xffffffff.toInt()), 0, 0))
    }

    @Test fun foregroundOverlapRejectsLowInformationAndCanBeCancelled() {
        val template = image(50, 20, 0xffffffff.toInt()).withPixels(listOf(4 to 4), 0xff000000.toInt())
        val source = image(50, 20, 0xffffffff.toInt())
        assertNull(LocalImageMatcher.foregroundOverlap(source, template, 0, 0))
        try {
            LocalImageMatcher.foregroundOverlap(source, template, 0, 0) { throw java.util.concurrent.CancellationException("cancelled") }
            fail("Expected cancellation")
        } catch (_: java.util.concurrent.CancellationException) { }
    }

    @Test fun foregroundOverlapIgnoresTransparentTemplatePixels() {
        val foreground = (2..7).flatMap { y -> (2..7).map { x -> x to y } }
        val opaque = image(30, 20, 0xffffffff.toInt()).withPixels(foreground, 0xff000000.toInt())
        val transparentPixels = opaque.argb.copyOf()
        for (y in 0 until 20) for (x in 20 until 30) transparentPixels[y * 30 + x] = 0
        val template = LocalImageMatcher.PixelImage(30, 20, transparentPixels)
        val noise = (0 until 20).flatMap { y -> (20 until 30).map { x -> x to y } }
        val source = opaque.withPixels(noise, 0xff000000.toInt())
        assertEquals(1.0, LocalImageMatcher.foregroundOverlap(source, template, 0, 0)!!, 0.0)
    }

    @Test fun foregroundAlternativeDetectsARepeatedTarget() {
        val glyphs = (0 until 3).flatMap { glyph ->
            (3..12).flatMap { y -> (0..3).map { x -> (5 + glyph * 12 + x) to y } }
        }
        val template = image(50, 20, 0xffffffff.toInt()).withPixels(glyphs, 0xff333333.toInt())
        val single = image(120, 100, 0xffffffff.toInt()).withPatch(template, 10, 10)
        val double = single.withPatch(template, 10, 60)
        val region = LocalImageMatcher.Region(0, 0, 120, 100)
        val first = LocalImageMatcher.find(single, template, region)
        assertTrue(!LocalImageMatcher.hasForegroundAlternative(single, template, region, first, 0.99, 0.90).found)
        val duplicate = LocalImageMatcher.find(double, template, region)
        assertTrue(LocalImageMatcher.hasForegroundAlternative(double, template, region, duplicate, 0.99, 0.90).found)
        val upper = LocalImageMatcher.Match(LocalImageMatcher.Region(10, 10, 60, 30), 1.0, 0)
        val lower = LocalImageMatcher.Match(LocalImageMatcher.Region(10, 60, 60, 80), 1.0, 0)
        assertTrue(LocalImageMatcher.hasForegroundAlternative(double, template, region, upper, 0.99, 0.90).found)
        assertTrue(LocalImageMatcher.hasForegroundAlternative(double, template, region, lower, 0.99, 0.90).found)
        val horizontal = single.withPatch(template, 65, 10)
        val left = LocalImageMatcher.Match(LocalImageMatcher.Region(10, 10, 60, 30), 1.0, 0)
        val right = LocalImageMatcher.Match(LocalImageMatcher.Region(65, 10, 115, 30), 1.0, 0)
        assertTrue(LocalImageMatcher.hasForegroundAlternative(horizontal, template, region, left, 0.99, 0.90).found)
        assertTrue(LocalImageMatcher.hasForegroundAlternative(horizontal, template, region, right, 0.99, 0.90).found)
    }
    @Test fun legacyCaptureUsesWidthScaleForBothAxesAcrossAspectRatios() {
        assertEquals(150 to 75, LocalImageMatcher.mappedTemplateSize(100, 50, 720, 1280, 1080, 2400, 1.0, true))
        assertEquals(150 to 94, LocalImageMatcher.mappedTemplateSize(100, 50, 720, 1280, 1080, 2400, 1.0, false))
        val original = patternedImage(20, 10)
        val (width, height) = LocalImageMatcher.mappedTemplateSize(20, 10, 720, 1280, 1080, 2400, 1.0, true)
        val scaled = LocalImageMatcher.resize(original, width, height)
        val match = LocalImageMatcher.find(image(100, 140, 0xff202020.toInt()).withPatch(scaled, 35, 70), scaled)
        assertEquals(LocalImageMatcher.Region(35, 70, 65, 85), match.region)
        assertEquals(1.0, match.similarity, 0.000001)
    }

    @Test fun legacyCaptureUsesFloatTruncationBeforeInternalDownscale() {
        assertEquals(25 to 10, LocalImageMatcher.mappedTemplateSize(17, 7, 720, 1280, 1080, 2400, 1.0, true))
        assertEquals(13 to 5, LocalImageMatcher.mappedTemplateSize(17, 7, 720, 1280, 1080, 2400, 0.5, true))
        assertEquals(26 to 13, LocalImageMatcher.mappedTemplateSize(17, 7, 720, 1280, 1080, 2400, 1.0, false))
        assertEquals(0 to 0, LocalImageMatcher.mappedTemplateSize(1, 7, 1000, 1000, 100, 100, 1.0, true))
    }

    @Test fun matchingChecksForCancellationDuringSearch() {
        var checkpoints = 0
        try {
            LocalImageMatcher.find(image(720, 1560, 0xffffffff.toInt()), patternedImage(50, 40)) {
                if (++checkpoints == 12) throw java.util.concurrent.CancellationException("cancelled")
            }
            fail("Expected cancellation during search")
        } catch (_: java.util.concurrent.CancellationException) {
            assertEquals(12, checkpoints)
        }
    }

    @Test fun findsSparseTextWithoutPositionHintOnLargeWhiteScreen() {
        val template = image(230, 52, 0xffffffff.toInt()).withPixels(
            (0 until 26).flatMap { i -> (0 until 8).map { y -> (22 + i * 7 + (y % 3)) to (18 + y) } },
            0xff555555.toInt()
        )
        val source = image(720, 1560, 0xffffffff.toInt()).withPatch(template, 120, 144)
        val match = LocalImageMatcher.find(source, template)
        assertEquals(LocalImageMatcher.Region(120, 144, 350, 196), match.region)
        assertTrue("similarity=${match.similarity}", match.similarity >= 0.95)
    }

    @Test fun sparseForegroundDoesNotMatchEmptyBackground() {
        val template = image(230, 52, 0xffffffff.toInt()).withPixels(
            listOf(22 to 18, 29 to 19, 36 to 20, 43 to 21), 0xff111111.toInt()
        )
        val match = LocalImageMatcher.find(image(720, 1560, 0xffffffff.toInt()), template)
        assertTrue("similarity=${match.similarity}", match.similarity < 0.95)
    }

    @Test fun findsSparseTemplatesAtSearchPartitionBoundaries() {
        val template = image(130, 40, 0xffffffff.toInt()).withPixels(
            (0 until 18).flatMap { i -> (0 until 6).map { y -> (10 + i * 6 + y % 2) to (12 + y) } },
            0xff333333.toInt()
        )
        val placements = listOf(116 to 306, 233 to 613, 350 to 920)
        for ((left, top) in placements) {
            val source = image(480, 960, 0xffffffff.toInt()).withPatch(template, left, top)
            val match = LocalImageMatcher.find(source, template)
            assertEquals("position=$left,$top score=${match.similarity}",
                LocalImageMatcher.Region(left, top, left + template.width, top + template.height), match.region)
        }
    }
    @Test
    fun findsExactTemplateAndReturnsSourceCoordinates() {
        val template = patternedImage(7, 5)
        val source = image(40, 30, 0xff202020.toInt()).withPatch(template, 19, 11)

        val match = LocalImageMatcher.find(source, template)

        assertEquals(LocalImageMatcher.Region(19, 11, 26, 16), match.region)
        assertEquals(1.0, match.similarity, 0.000001)
        assertTrue(match.evaluatedCandidates > 0)
    }

    @Test
    fun reportsLowSimilarityWhenTemplateIsAbsent() {
        val source = image(32, 24, 0xff101010.toInt())
        val template = patternedImage(6, 4)

        val match = LocalImageMatcher.find(source, template)

        assertTrue(match.similarity < 0.8)
    }

    @Test
    fun honorsSearchRegion() {
        val template = patternedImage(5, 5)
        val source = image(30, 20, 0xff303030.toInt())
            .withPatch(template, 2, 3)
            .withPatch(template, 22, 12)

        val match = LocalImageMatcher.find(
            source,
            template,
            LocalImageMatcher.Region(15, 8, 30, 20)
        )

        assertEquals(LocalImageMatcher.Region(22, 12, 27, 17), match.region)
        assertEquals(1.0, match.similarity, 0.000001)
    }

    @Test
    fun matchesTemplateAfterLegacyScreenScaling() {
        val originalTemplate = patternedImage(4, 3)
        val scaledTemplate = LocalImageMatcher.resize(originalTemplate, 8, 6)
        val source = image(48, 36, 0xff222222.toInt()).withPatch(scaledTemplate, 25, 14)

        val match = LocalImageMatcher.find(source, scaledTemplate)

        assertEquals(LocalImageMatcher.Region(25, 14, 33, 20), match.region)
        assertEquals(1.0, match.similarity, 0.000001)
    }

    @Test
    fun whiteBackgroundDoesNotHideDifferentForegroundContent() {
        val template = image(20, 8, 0xffffffff.toInt()).withPixels(
            listOf(2 to 2, 3 to 2, 4 to 2, 2 to 3, 4 to 3, 2 to 4, 3 to 4, 4 to 4),
            0xff111111.toInt()
        )
        val differentRow = image(20, 8, 0xffffffff.toInt()).withPixels(
            listOf(12 to 2, 13 to 2, 14 to 2, 12 to 3, 13 to 3, 14 to 3, 13 to 4),
            0xff111111.toInt()
        )
        val source = image(28, 14, 0xffffffff.toInt()).withPatch(differentRow, 4, 3)

        val match = LocalImageMatcher.find(source, template)

        assertTrue(match.similarity < 0.88)
    }

    private fun patternedImage(width: Int, height: Int): LocalImageMatcher.PixelImage {
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            val red = (x * 37 + y * 11 + 40) and 0xff
            val green = (x * 17 + y * 43 + 70) and 0xff
            val blue = (x * 53 + y * 7 + 20) and 0xff
            (0xff shl 24) or (red shl 16) or (green shl 8) or blue
        }
        return LocalImageMatcher.PixelImage(width, height, pixels)
    }

    private fun image(width: Int, height: Int, color: Int) =
        LocalImageMatcher.PixelImage(width, height, IntArray(width * height) { color })

    private fun LocalImageMatcher.PixelImage.withPatch(
        patch: LocalImageMatcher.PixelImage,
        left: Int,
        top: Int
    ): LocalImageMatcher.PixelImage {
        val copy = argb.copyOf()
        for (y in 0 until patch.height) {
            for (x in 0 until patch.width) {
                copy[(top + y) * width + left + x] = patch[x, y]
            }
        }
        return LocalImageMatcher.PixelImage(width, height, copy)
    }

    private fun LocalImageMatcher.PixelImage.withPixels(points: List<Pair<Int, Int>>, color: Int): LocalImageMatcher.PixelImage {
        val copy = argb.copyOf()
        points.forEach { (x, y) -> copy[y * width + x] = color }
        return LocalImageMatcher.PixelImage(width, height, copy)
    }
}
