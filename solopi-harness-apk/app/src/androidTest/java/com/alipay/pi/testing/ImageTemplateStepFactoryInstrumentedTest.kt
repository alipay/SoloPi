package com.alipay.pi.testing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageTemplateStepFactoryInstrumentedTest {
    @Test
    fun cropEncodePreservesTemplateToScreenScale() {
        val screenshot = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xfff5f7fa.toInt())
            for (y in 25 until 75) {
                for (x in 50 until 150) {
                    setPixel(x, y, if ((x + y) % 2 == 0) 0xff1565c0.toInt() else 0xff2196f3.toInt())
                }
            }
        }
        try {
            val encoded = ImageTemplateStepFactory.encode(
                screenshot,
                NormalizedImageSelection(0.25f, 0.25f, 0.75f, 0.75f)
            )
            val bytes = Base64.decode(encoded.base64, Base64.DEFAULT)
            val template = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            try {
                assertEquals(100, template.width)
                assertEquals(50, template.height)
                assertEquals(200, encoded.sourceScreenWidth)
                assertEquals(100, encoded.sourceScreenHeight)
                assertEquals(PixelRegion(50, 25, 150, 75), encoded.sourceRegion)
                assertTrue(bytes.size <= ImageTemplateLimits.MAX_ENCODED_BYTES)
            } finally {
                template.recycle()
            }
        } finally {
            screenshot.recycle()
        }
    }
}
