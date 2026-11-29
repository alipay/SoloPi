package com.alipay.pi.skill.builtin

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OcrFrameComparisonInstrumentedTest {
    @Test fun requiresEveryPixelAndDimensionToMatch() {
        val first = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        val identical = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        val resized = Bitmap.createBitmap(40, 31, Bitmap.Config.ARGB_8888)
        try {
            first.eraseColor(Color.WHITE)
            identical.eraseColor(Color.WHITE)
            assertTrue(sameOcrFrame(first, identical))
            identical.setPixel(39, 29, Color.BLACK)
            assertFalse(sameOcrFrame(first, identical))
            assertFalse(sameOcrFrame(first, resized))
        } finally {
            first.recycle()
            identical.recycle()
            resized.recycle()
        }
        assertFalse(sameOcrFrame(first, identical))
    }

    @Test fun ignoresChangesOnlyWithinUnchangedProtectedWindow() {
        val first = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        val after = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        val keyboard = listOf(Rect(0, 20, 40, 30))
        try {
            first.eraseColor(Color.WHITE)
            after.eraseColor(Color.WHITE)
            after.setPixel(20, 25, Color.BLACK)
            assertTrue(sameOcrFrame(first, after, keyboard, keyboard))
            after.setPixel(20, 19, Color.BLACK)
            assertFalse(sameOcrFrame(first, after, keyboard, keyboard))
            after.setPixel(20, 19, Color.WHITE)
            assertFalse(sameOcrFrame(first, after, keyboard, listOf(Rect(0, 19, 40, 30))))
            assertFalse(sameOcrFrame(first, after, keyboard, emptyList()))
            assertFalse(sameOcrFrame(first, after, listOf(Rect(-1, 20, 40, 30)), listOf(Rect(-1, 20, 40, 30))))
        } finally {
            first.recycle()
            after.recycle()
        }
    }
}
