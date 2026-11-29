package com.alipay.pi.service.accessibility

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalScreenOcrInstrumentedTest {
    private val ocr = LocalScreenOcr()

    @Test fun bundledModelsReadChineseAndLatinWithoutRecyclingSource() = runBlocking {
        val bitmap = Bitmap.createBitmap(1200, 400, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 90f }
                drawText("朋友圈 测试", 50f, 140f, paint)
                drawText("HELLO 123", 50f, 300f, paint)
            }
            val result = withTimeout(30_000) { ocr.recognize(bitmap) }
            assertTrue(result.status != OcrStatus.FAILED)
            assertTrue(result.lines.any { it.text.contains("HELLO", ignoreCase = true) })
            assertTrue(result.lines.any { line -> line.text.any { it in '\u4e00'..'\u9fff' } })
            assertTrue(result.lines.all { it.bounds.left >= 0 && it.bounds.top >= 0 && it.bounds.right <= bitmap.width && it.bounds.bottom <= bitmap.height })
            assertFalse(bitmap.isRecycled)
        } finally { bitmap.recycle() }
    }

    @Test fun emptyImageIsSuccessfulAndNotAnOcrError() = runBlocking {
        val bitmap = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val result = withTimeout(30_000) { ocr.recognize(bitmap) }
            assertEquals(OcrStatus.COMPLETE, result.status)
            assertTrue(result.lines.isEmpty())
            assertFalse(bitmap.isRecycled)
        } finally { bitmap.recycle() }
    }

    @Test fun cancellationLeavesSourceValidAndDoesNotBlockNextRequest() = runBlocking {
        val bitmap = Bitmap.createBitmap(1000, 1600, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val pending = launch { ocr.recognize(bitmap) }
            delay(20)
            pending.cancelAndJoin()
            assertFalse(bitmap.isRecycled)
            val next = withTimeout(30_000) { ocr.recognize(bitmap) }
            assertTrue(next.status != OcrStatus.FAILED)
        } finally { bitmap.recycle() }
    }
}
