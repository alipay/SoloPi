package com.alipay.pi.testing

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PerformanceResponseFlowInstrumentedTest {
    @Test fun realAccessibilityClickIsPersistedAndShownOnOverlay() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableResponseFlow") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val db = dependencies.database()
        assertEquals(null, db.performanceSessionDao().getRunning())
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.setOnAccessibilityEventListener { event ->
            if (event.packageName?.toString() == "com.alipay.pi.test" && event.eventType in setOf(
                    android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED,
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) {
                val source = event.source
                try { android.util.Log.i("ResponseFlowFixture", "type=${event.eventType} uptime=${event.eventTime} source=${source?.hashCode()} window=${event.windowId}") }
                finally { source?.recycle() }
            }
        }
        for (command in listOf("settings delete secure enabled_accessibility_services",
            "settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService",
            "settings put secure accessibility_enabled 1")) {
            automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
        }
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val id = "response-flow-${UUID.randomUUID()}"
        try {
            app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_node_type_fixture", true).putExtra("delayed_response_fixture", InstrumentationRegistry.getArguments().getString("immediateResponse") != "1")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) {
                while (true) {
                    val root = AccessibilityCoreService.instance?.getActiveWindowRoot()
                    val ready = try { root?.findAccessibilityNodeInfosByText("legacy-node-type-target")?.isNotEmpty() == true } finally { root?.recycle() }
                    if (ready) break
                    delay(100)
                }
            }
            val start = dependencies.workflow().executeProtected("solopi://startaction/performance?action=start&mode=display&targetApp=com.alipay.pi.test&items=Response&sampling_policy=legacy_per_metric&sessionId=$id")
            assertTrue(start.message, start.success)
            val root = requireNotNull(AccessibilityCoreService.instance?.getActiveWindowRoot())
            try {
                val node = root.findAccessibilityNodeInfosByText("legacy-node-type-target").single()
                assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                node.recycle()
            } finally { root.recycle() }
            val event = withTimeout(15_000) {
                while (true) {
                    val events = db.performanceResponseEventDao().getBySession(id)
                    if (events.isNotEmpty()) return@withTimeout events.single()
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE") error("no response event")
            }
            if (InstrumentationRegistry.getArguments().getString("immediateResponse") == "1") assertEquals(0L, event.responseTimeMs)
            val expected = app.getString(com.alipay.pi.R.string.perf_overlay_response_values, event.responseTimeMs, event.refreshTimeMs)
            withTimeout(10_000) {
                while (true) {
                    val found = AccessibilityCoreService.instance?.windows.orEmpty().any { window ->
                        val node = window.root
                        try { node?.findAccessibilityNodeInfosByText(expected)?.isNotEmpty() == true } finally { node?.recycle(); window.recycle() }
                    }
                    if (found) break
                    delay(100)
                }
            }
            val stop = dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&mode=display&sessionId=$id")
            assertTrue(stop.message, stop.success)
        } finally {
            automation.setOnAccessibilityEventListener(null)
            if (db.performanceSessionDao().getRunning()?.id == id)
                dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&mode=display&sessionId=$id")
            db.performanceSessionDao().delete(id)
        }
    }
}
