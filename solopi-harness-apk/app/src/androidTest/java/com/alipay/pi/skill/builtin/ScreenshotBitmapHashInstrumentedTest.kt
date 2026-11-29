package com.alipay.pi.skill.builtin

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotBitmapHashInstrumentedTest {
    @Test fun hardwareAndSoftwarePixelsProduceTheSameRegionHash() {
        val software = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        software.eraseColor(Color.WHITE)
        software.setPixel(8, 8, Color.RED)
        val hardware = software.copy(Bitmap.Config.HARDWARE, false)
        assertNotNull("Hardware bitmap unavailable", hardware)
        try {
            val expected = bitmapRegionHash(software, 4, 4, 8, 8)
            assertEquals(expected, bitmapRegionHash(requireNotNull(hardware), 4, 4, 8, 8))
            assertFalse("The source bitmap belongs to the caller", hardware.isRecycled)
            software.setPixel(0, 0, Color.BLUE)
            assertEquals(expected, bitmapRegionHash(software, 4, 4, 8, 8))
            software.setPixel(8, 8, Color.BLUE)
            assertNotEquals(expected, bitmapRegionHash(software, 4, 4, 8, 8))
        } finally {
            hardware?.recycle()
            software.recycle()
        }
    }
}
