package com.alipay.pi.ui.test.chart

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.drawToBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PerformanceLineRenderInstrumentedTest {
    @Test fun denseCurvePreservesGapsAndIsolatedPoints() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val data = List<Float?>(601) { index -> if (index in 0..99 || index in 200..299 || index == 400) 0.5f else null }
        lateinit var view: ComposeView
        var bitmap: Bitmap? = null
        try {
            instrumentation.runOnMainSync {
                view = ComposeView(activity).apply {
                    setContent {
                        Canvas(Modifier.fillMaxSize().background(Color.White)) {
                            drawDataLine(data, 0f, size.width, size.height, 0f, 1f, Color.Red)
                        }
                    }
                }
                activity.setContentView(view)
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync { bitmap = view.drawToBitmap() }
            val image = requireNotNull(bitmap)
            fun colorAt(index: Int): Int = image.getPixel((image.width * index / 600).coerceAtMost(image.width - 1), image.height / 2)
            fun isRed(color: Int) = android.graphics.Color.red(color) > 200 && android.graphics.Color.green(color) < 80 && android.graphics.Color.blue(color) < 80
            assertTrue("First segment must be drawn", isRed(colorAt(50)))
            assertTrue("Gap must remain blank", !isRed(colorAt(150)))
            assertTrue("Second segment must be drawn", isRed(colorAt(250)))
            assertTrue("Isolated point must remain visible", isRed(colorAt(400)))
            assertTrue("Area after isolated point must remain blank", !isRed(colorAt(450)))
        } finally {
            bitmap?.recycle()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
