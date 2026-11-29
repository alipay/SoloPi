package com.alipay.pi.ui.performance

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.ProcessPerformance
import com.alipay.pi.ui.test.chart.ChartMode
import com.alipay.pi.ui.test.chart.PerformanceChartsCard
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivateDirtyDisplayInstrumentedTest {
    @Test fun latestAndHistoryShowCollectedValues() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val sample = PerformanceSnapshot(timestampMs = 1_000, metricKey = "Memory", appPssMb = 42f,
            appPrivateDirtyMb = 12.3f, totalMemMb = 4000, availMemMb = 1500,
            processes = listOf(ProcessPerformance(42, "fixture", pssMb = 20f, privateDirtyMb = 7.8f)))
        val label = context.getString(R.string.perf_memory_private_dirty)
        val usedLabel = context.getString(R.string.perf_device_used_memory)
        val currentLabel = context.getString(R.string.perf_overlay_battery_current)
        val voltageLabel = context.getString(R.string.perf_battery_voltage_history)
        val battery = PerformanceSnapshot(timestampMs = 2_000, metricKey = "Battery", batteryCurrentMa = -123.4f, batteryVoltageMv = 4100)
        val automation = instrumentation.uiAutomation
        fun contains(node: AccessibilityNodeInfo?, text: String): Boolean {
            node ?: return false
            if (node.text?.toString()?.contains(text) == true && node.isVisibleToUser) return true
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { if (contains(child, text)) return true } finally { child.recycle() }
            }
            return false
        }
        fun waitFor(text: String): Boolean {
            repeat(12) {
                instrumentation.waitForIdleSync()
                val root = automation.rootInActiveWindow
                val found = try { contains(root, text) } finally { root?.recycle() }
                if (found) return true
                automation.executeShellCommand("input swipe 500 1400 500 700 300").use { fd -> java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() } }
            }
            return false
        }
        try {
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply {
                setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { LatestMetrics(listOf(sample, battery), 2) } } }
            }) }
            assertTrue("Latest sample must display private dirty", waitFor("$label: 12.3 MB"))
            assertTrue("Latest sample must display device used memory", waitFor("$usedLabel: 2500 MB"))
            assertTrue("Sparse battery sample must show current and voltage", waitFor("$currentLabel: -123.4 mA  ·  $voltageLabel: 4100 mV"))
            assertTrue("Process sample must display private dirty", waitFor("$label 7.8 MB"))
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply {
                setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                    LatestMetrics(listOf(PerformanceSnapshot(timestampMs = 3_000, batteryCurrentMa = Float.NaN)), 1)
                } } }
            }) }
            assertTrue("Unavailable battery values must not appear as zero", waitFor("$currentLabel: --  ·  $voltageLabel: --"))
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply {
                setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                    PerformanceChartsCard(ChartMode.SINGLE_REPORT, snapshots = listOf(sample), sessionTimeline = true)
                } } }
            }) }
            assertTrue("Session history must show the app metric", waitFor(label))
            assertTrue("Session history must show device used memory", waitFor(usedLabel))
            assertTrue("Session history must show the process metric", waitFor("fixture (PID 42) · $label"))
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
}
