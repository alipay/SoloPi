package com.alipay.pi.testing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/** Opt-in diagnostic using fixed, externally supplied test-fixture images. */
@RunWith(AndroidJUnit4::class)
class ImageForegroundDiagnosticInstrumentedTest {
    @Test fun comparesFirstAndSecondCrossDeviceCandidates() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableImageDiagnostic") == "1")
        val source = requireNotNull(BitmapFactory.decodeFile("/data/local/tmp/solopi-image-fixture-screen.png"))
        val template = requireNotNull(BitmapFactory.decodeFile("/data/local/tmp/solopi-image-fixture-template.png"))
        val scale = minOf(1.0, 1920.0 / maxOf(source.width, source.height))
        val screen = Bitmap.createScaledBitmap(source, (source.width * scale).roundToInt(), (source.height * scale).roundToInt(), true)
        val target = Bitmap.createScaledBitmap(template, (template.width * scale * 0.95).roundToInt(), (template.height * scale * 0.95).roundToInt(), true)
        fun pixels(bitmap: Bitmap): LocalImageMatcher.PixelImage {
            val values = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(values, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return LocalImageMatcher.PixelImage(bitmap.width, bitmap.height, values)
        }
        try {
            val src = pixels(screen); val tmpl = pixels(target)
            val first = LocalImageMatcher.find(src, tmpl)
            val firstForeground = LocalImageMatcher.foregroundOverlap(src, tmpl, first.region.left, first.region.top)
            val below = LocalImageMatcher.Region(0, first.region.top + 8, src.width, src.height)
            val second = LocalImageMatcher.find(src, tmpl, below)
            val secondForeground = LocalImageMatcher.foregroundOverlap(src, tmpl, second.region.left, second.region.top)
            assertNotNull(firstForeground); assertNotNull(secondForeground)
            println("IMAGE_DIAGNOSTIC first_similarity=${first.similarity} first_foreground=$firstForeground second_similarity=${second.similarity} second_foreground=$secondForeground")
            for (row in 0..10) {
                val estimated = 252 + row * 126
                val top = (estimated - 12).coerceAtLeast(0)
                val bottom = (estimated + 13 + tmpl.height).coerceAtMost(src.height)
                if (bottom - top < tmpl.height) continue
                val match = LocalImageMatcher.find(src, tmpl, LocalImageMatcher.Region(0, top, src.width, bottom))
                val overlap = LocalImageMatcher.foregroundOverlap(src, tmpl, match.region.left, match.region.top)
                println("IMAGE_ROW row=$row similarity=${match.similarity} foreground=$overlap")
            }
        } finally {
            if (screen !== source) screen.recycle()
            if (target !== template) target.recycle()
            source.recycle(); template.recycle()
        }
    }
}
