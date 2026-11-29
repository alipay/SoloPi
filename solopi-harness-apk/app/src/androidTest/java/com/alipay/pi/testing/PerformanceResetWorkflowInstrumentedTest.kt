package com.alipay.pi.testing

import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.R
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.google.gson.JsonParser
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class PerformanceResetWorkflowInstrumentedTest {
    @Test fun overlayResetPersistsBoundariesAndKeepsSampling() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePerformanceReset") == "1")
        val app = instrumentation.targetContext.applicationContext
        assumeTrue(Settings.canDrawOverlays(app))
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val db = deps.database()
        assertNull(db.performanceSessionDao().getRunning())
        val id = "reset-fixture-${UUID.randomUUID()}"
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val info = automation.serviceInfo
        info.flags = info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        fun click(label: String): Boolean {
            for (window in automation.windows) {
                try {
                    val root = window.root ?: continue
                    try {
                        val nodes = root.findAccessibilityNodeInfosByText(label)
                        try {
                            if (nodes.any { it.text?.toString() == label && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }) return true
                        } finally { nodes.forEach { it.recycle() } }
                    } finally { root.recycle() }
                } finally { window.recycle() }
            }
            return false
        }
        try {
            app.startActivity(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            PerformanceSessionService.start(app, id, "Reset fixture", app.packageName, 1000, setOf("Network", "Battery"), showOverlay = true)
            withTimeout(30_000) { while (db.performanceSampleDao().getBySession(id).isEmpty()) delay(100) }
            for ((metric, label) in listOf("Battery" to R.string.perf_reset_battery, "Network" to R.string.perf_reset_network)) {
                withTimeout(15_000) { while (!click(app.getString(label))) delay(100) }
                withTimeout(15_000) { while (db.performanceResetEventDao().getBySession(id).none { it.metric == metric }) delay(100) }
            }
            val events = db.performanceResetEventDao().getBySession(id)
            assertEquals(setOf("Battery", "Network"), events.map { it.metric }.toSet())
            val boundary = events.maxOf { it.afterSampleId }
            withTimeout(20_000) { while (db.performanceSampleDao().getBySession(id).none { it.id > boundary }) delay(100) }
            PerformanceSessionService.stop(app, id)
            withTimeout(20_000) { while (db.performanceSessionDao().getById(id)?.status == "running") delay(100) }
            val repository = com.alipay.pi.data.repository.PerformanceSessionRepository(db.performanceSessionDao(), db.performanceSampleDao(),
                db.performanceResponseEventDao(), com.google.gson.Gson(), db.performanceResetEventDao())
            val json = JsonParser.parseString(requireNotNull(repository.exportSessionJson(id))).asJsonObject
            assertEquals(2, json.getAsJsonArray("resetEvents").size())
            assertTrue(json.getAsJsonArray("samples").size() >= 2)
            val networkBoundary = events.single { it.metric == "Network" }.afterSampleId
            val firstAfter = db.performanceSampleDao().getBySession(id).first { it.id > networkBoundary && it.deviceRxBytes != null }
            val archive = ByteArrayOutputStream()
            assertTrue(repository.exportSessionCsvZip(id, archive))
            val entries = mutableMapOf<String, String>()
            ZipInputStream(ByteArrayInputStream(archive.toByteArray())).use { zip ->
                while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
            }
            val networkCsv = entries.entries.single { it.key.startsWith("sessionDeviceRx_Network_") }.value
            assertTrue("Reset baseline missing from CSV", networkCsv.lines().any { it.startsWith("${firstAfter.timestampMs},0.0,") })
        } finally {
            PerformanceSessionService.stop(app, id)
            withTimeout(20_000) { while (db.performanceSessionDao().getById(id)?.status == "running") delay(100) }
            db.performanceSessionDao().delete(id)
        }
    }
}
