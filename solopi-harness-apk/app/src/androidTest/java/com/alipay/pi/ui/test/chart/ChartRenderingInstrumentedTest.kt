package com.alipay.pi.ui.test.chart

import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChartRenderingInstrumentedTest {
    @Test fun missingSampleDoesNotDrawAConnectingLine() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val data = mutableStateOf(listOf<Float?>(1f, null, 1f))
        try {
            instrumentation.runOnMainSync {
                activity.setContentView(ComposeView(activity).apply {
                    setContent { MaterialTheme { PerformanceLineChart(data.value, listOf("1", "2", "3"), "Fixture", "unit", lineColor = Color.Red) } }
                })
            }
            fun countRedInMiddle(): Int {
                instrumentation.waitForIdleSync()
                Thread.sleep(500)
                val image = instrumentation.uiAutomation.takeScreenshot()
                try {
                    var count = 0
                    for (y in 0 until image.height) for (x in image.width * 45 / 100 until image.width * 55 / 100) {
                        val pixel = image.getPixel(x, y)
                        if (android.graphics.Color.red(pixel) > 220 && android.graphics.Color.green(pixel) < 60 && android.graphics.Color.blue(pixel) < 60) count++
                    }
                    return count
                } finally { image.recycle() }
            }
            val gap = countRedInMiddle()
            instrumentation.runOnMainSync { data.value = listOf(1f, 1f, 1f) }
            val connected = countRedInMiddle()
            assertEquals("A missing sample must not draw a line across the gap", 0, gap)
            assertTrue("Continuous data should draw a visible line: $connected", connected > 20)
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
}
