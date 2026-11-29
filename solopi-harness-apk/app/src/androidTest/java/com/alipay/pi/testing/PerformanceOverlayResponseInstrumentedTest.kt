package com.alipay.pi.testing

import android.content.Context
import android.provider.Settings
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PerformanceOverlayResponseInstrumentedTest {
    @Test fun resetControlsClearOnlyTheirLiveMetric() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(Settings.canDrawOverlays(context))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var overlay: PerformanceOverlay
        val requests = mutableListOf<String>()
        overlay = PerformanceOverlay(context) { metric -> requests.add(metric); overlay.reset(metric) }
        val content = PerformanceOverlay::class.java.getDeclaredField("content").apply { isAccessible = true }
        val networkButton = PerformanceOverlay::class.java.getDeclaredField("networkReset").apply { isAccessible = true }
        val batteryButton = PerformanceOverlay::class.java.getDeclaredField("batteryReset").apply { isAccessible = true }
        fun text() = (content.get(overlay) as TextView).text.toString()
        try {
            instrumentation.runOnMainSync {
                overlay.show()
                val items = setOf("Network", "Battery")
                overlay.update(PerformanceCollector.Snapshot(1000, deviceRxBytes = 100, deviceTxBytes = 100,
                    appUidRxBytes = 100, appUidTxBytes = 100, batteryCurrentMa = -10f, batteryPowerMw = -40f), items)
                overlay.update(PerformanceCollector.Snapshot(2000, deviceRxBytes = 200, deviceTxBytes = 200,
                    appUidRxBytes = 200, appUidTxBytes = 200, batteryCurrentMa = -20f, batteryPowerMw = -80f), items)
                assertTrue(text().contains("15.0 mA"))
                assertTrue((batteryButton.get(overlay) as TextView).performClick())
                assertEquals(listOf("Battery"), requests)
                assertTrue(text().contains("${context.getString(R.string.perf_reset_current_average)}: --"))
                overlay.update(PerformanceCollector.Snapshot(3000, deviceRxBytes = 300, deviceTxBytes = 300,
                    appUidRxBytes = 300, appUidTxBytes = 300, batteryCurrentMa = -30f, batteryPowerMw = -120f), items)
                assertTrue(text().contains("30.0 mA"))
                assertTrue((networkButton.get(overlay) as TextView).performClick())
                assertEquals(listOf("Battery", "Network"), requests)
                assertTrue(text().contains("${context.getString(R.string.perf_reset_device_total)}: -- / --"))
                assertTrue(text().contains("30.0 mA"))
            }
        } finally { instrumentation.runOnMainSync { overlay.hide() } }
    }
    @Test fun longMetricListScrollsWithoutMovingCloseButton() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(Settings.canDrawOverlays(context))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val overlay = PerformanceOverlay(context)
        val rootField = PerformanceOverlay::class.java.getDeclaredField("view").apply { isAccessible = true }
        val contentField = PerformanceOverlay::class.java.getDeclaredField("content").apply { isAccessible = true }
        try {
            instrumentation.runOnMainSync {
                overlay.show()
                (contentField.get(overlay) as TextView).text = (1..100).joinToString("\n") { "Metric $it" }
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val root = rootField.get(overlay) as LinearLayout
                val close = (root.getChildAt(0) as LinearLayout).getChildAt(1)
                val scroll = root.getChildAt(1) as ScrollView
                assertTrue(close.isShown)
                assertTrue(scroll.height <= context.resources.displayMetrics.heightPixels / 2)
                assertTrue(scroll.getChildAt(0).height > scroll.height)
                scroll.isSmoothScrollingEnabled = false
                scroll.fullScroll(View.FOCUS_DOWN)
                assertTrue(scroll.scrollY >= scroll.getChildAt(0).height - scroll.height)
                assertTrue(close.isShown)
            }
        } finally { instrumentation.runOnMainSync { overlay.hide() } }
    }

    @Test fun dragHandleMovesWindowAndCloseStillWorks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(Settings.canDrawOverlays(context))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val overlay = PerformanceOverlay(context)
        val rootField = PerformanceOverlay::class.java.getDeclaredField("view").apply { isAccessible = true }
        try {
            instrumentation.runOnMainSync { overlay.show() }
            instrumentation.waitForIdleSync()
            val root = rootField.get(overlay) as LinearLayout
            val header = root.getChildAt(0) as LinearLayout
            val handle = header.getChildAt(0)
            instrumentation.runOnMainSync {
                val x = handle.width / 2f
                val y = handle.height / 2f
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, offset: Long, px: Float, py: Float) {
                    val event = MotionEvent.obtain(down, down + offset, action, px, py, 0)
                    try { assertTrue(handle.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0, x, y)
                send(MotionEvent.ACTION_MOVE, 40, x - 150f, y + 180f)
                send(MotionEvent.ACTION_UP, 80, x - 150f, y + 180f)
                val params = root.layoutParams as WindowManager.LayoutParams
                assertTrue("Window did not move left", params.x > 0)
                assertTrue("Window did not move down", params.y > 120)
                assertTrue(params.x <= context.resources.displayMetrics.widthPixels - root.width)
                assertTrue(params.y <= context.resources.displayMetrics.heightPixels - root.height)
                assertTrue(header.getChildAt(1).performClick())
                assertEquals(null, rootField.get(overlay))
                overlay.update(PerformanceCollector.Snapshot(5000, appPssMb = 33f), setOf("Memory"))
                overlay.show()
                val reopened = rootField.get(overlay) as LinearLayout
                val content = (reopened.getChildAt(1) as ScrollView).getChildAt(0) as TextView
                assertTrue(content.text.toString().contains("33.0 MB"))
                overlay.show()
                assertTrue(rootField.get(overlay) === reopened)
            }
        } finally { instrumentation.runOnMainSync { overlay.hide() } }
    }

    @Test fun responseOnlyAndMixedMetricsRenderInBothSamplingModes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assumeTrue(Settings.canDrawOverlays(context))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val overlay = PerformanceOverlay(context)
        val content = PerformanceOverlay::class.java.getDeclaredField("content").apply { isAccessible = true }
        fun text() = (content.get(overlay) as TextView).text.toString()
        val event = ResponseTimeEventDraft("test", 1000, null, 0, 42, 1)
        try {
            instrumentation.runOnMainSync {
                overlay.show()
                overlay.updateResponse(null, setOf("Response"), true)
                assertEquals(context.getString(R.string.perf_overlay_response_unavailable), text())
                overlay.updateResponse(event, setOf("Response"), true)
                assertEquals(context.getString(R.string.perf_overlay_response_values, 0L, 42L), text())
                val items = setOf("CPU", "Response")
                overlay.updateMetric("CPU", PerformanceCollector.Snapshot(1000, appCpuPercent = 4f), items)
                assertTrue(text().contains(context.getString(R.string.perf_overlay_response_values, 0L, 42L)))
                overlay.update(PerformanceCollector.Snapshot(2000, appCpuPercent = 5f), items)
                overlay.updateResponse(event.copy(responseTimeMs = 7), items, false)
                assertTrue(text().contains(context.getString(R.string.perf_overlay_response_values, 7L, 42L)))
                val metrics = setOf("CPU", "Memory", "Status")
                overlay.update(PerformanceCollector.Snapshot(3000, appCpuPercent = 0f, totalCpuPercent = 30f,
                    appPssMb = 12f, appPrivateDirtyMb = Float.NaN, totalMemMb = 4000, availMemMb = 1500, processVmSizeMb = 100f,
                    processVmRssMb = 15f, processThreadCount = 4), metrics)
                assertTrue(text().contains("0.0 %"))
                assertTrue(text().contains("30.0 %"))
                assertTrue(text().contains("Private Dirty: --"))
                assertTrue(text().contains("${context.getString(R.string.perf_device_used_memory)}: 2500 MB"))
                assertTrue(text().contains("VmSize: 100.0 MB"))
                assertTrue(text().contains("VmRSS: 15.0 MB"))
                overlay.updateMetric("Status", PerformanceCollector.Snapshot(4000, processVmSizeMb = 200f), metrics)
                assertTrue(text().contains("VmSize: 200.0 MB"))
                assertTrue(text().contains("VmRSS: --"))
                overlay.updateMetric("Memory", PerformanceCollector.Snapshot(4000, totalMemMb = 1000, availMemMb = 1001), metrics)
                assertTrue(text().contains("${context.getString(R.string.perf_device_used_memory)}: --"))
                overlay.updateMetric("Memory", PerformanceCollector.Snapshot(5000, totalMemMb = 1000, availMemMb = 1000), metrics)
                assertTrue(text().contains("${context.getString(R.string.perf_device_used_memory)}: 0 MB"))
                overlay.update(PerformanceCollector.Snapshot(5000, batteryCurrentMa = -10f, batteryPowerMw = -40f,
                    batteryTemperatureC = 25f, cpuTemperatureC = Float.NaN), setOf("Battery", "Temperature"))
                assertTrue(text().contains("-10.0 mA"))
                assertTrue(text().contains("-40.0 mW"))
                assertTrue(text().contains("25.0 °C"))
                assertTrue(text().contains("${context.getString(R.string.perf_metric_cpu_temperature)}: --"))
                val batteryItems = setOf("Battery", "Temperature")
                overlay.updateMetric("Battery", PerformanceCollector.Snapshot(6000, batteryCurrentMa = 0f), batteryItems)
                overlay.updateMetric("Temperature", PerformanceCollector.Snapshot(7000, batteryTemperatureC = 30f), batteryItems)
                assertTrue(text().contains("0.0 mA"))
                assertTrue(text().contains("30.0 °C"))
                assertTrue(text().contains("${context.getString(R.string.perf_battery_power_system)}: --"))
            }
        } finally { instrumentation.runOnMainSync { overlay.hide() } }
    }
}
