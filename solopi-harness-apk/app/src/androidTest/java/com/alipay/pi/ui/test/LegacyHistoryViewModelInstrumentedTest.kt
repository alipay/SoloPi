package com.alipay.pi.ui.test

import android.content.Context
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.testing.LegacyHistoryDocuments
import com.alipay.pi.testing.LegacyHistoryStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import android.app.UiAutomation

@RunWith(AndroidJUnit4::class)
class LegacyHistoryViewModelInstrumentedTest {
    private fun history(context: Context) = dagger.hilt.android.EntryPointAccessors.fromApplication(
        context.applicationContext, com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java).history()
    @Test fun returningToListCancelsStreamingChart() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = context.getSharedPreferences("legacy_history_tree", Context.MODE_PRIVATE)
        val previous = prefs.getString("uri", null)
        val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-chart-slow")
        lateinit var model: LegacyHistoryViewModel
        fun waitUntil(condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 15_000
            while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(condition())
        }
        try {
            prefs.edit().putString("uri", tree.toString()).commit()
            instrumentation.runOnMainSync { model = LegacyHistoryViewModel(context, history(context)); model.start("performance") }
            waitUntil { !model.state.value.loading && model.state.value.records.isNotEmpty() }
            instrumentation.runOnMainSync { model.open(model.state.value.records.single()) }
            waitUntil { !model.state.value.loading && model.state.value.detail != null }
            val streamId = com.alipay.pi.debug.LegacyHistoryFixtureProvider.slowStreamsOpened.get() + 1
            instrumentation.runOnMainSync { model.openChart("cpu_app_1000_2000.csv") }
            waitUntil { com.alipay.pi.debug.LegacyHistoryFixtureProvider.slowStreamsOpened.get() >= streamId }
            instrumentation.runOnMainSync { model.backToList() }
            waitUntil { com.alipay.pi.debug.LegacyHistoryFixtureProvider.slowStreamsClosed.get() >= streamId }
            assertTrue(model.state.value.detail == null && model.state.value.chart == null && !model.state.value.chartLoading && !model.state.value.chartError)
        } finally { prefs.edit().apply { if (previous == null) remove("uri") else putString("uri", previous) }.commit() }
    }
    @Test fun largeLegacyCsvRendersChartAndFullStatistics() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = context.getSharedPreferences("legacy_history_tree", Context.MODE_PRIVATE)
        val previous = prefs.getString("uri", null)
        val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-chart-huge")
        val automation = instrumentation.uiAutomation
        fun waitNode(label: String): AccessibilityNodeInfo {
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                val root = automation.rootInActiveWindow
                fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                    if (node.text?.toString() == label) return AccessibilityNodeInfo.obtain(node)
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        val result = try { find(child) } finally { child.recycle() }
                        if (result != null) return result
                    }
                    return null
                }
                val found = root?.let { try { find(it) } finally { it.recycle() } }
                if (found != null) return found
                Thread.sleep(50)
            }
            throw AssertionError("Expected history node not found: $label")
        }
        fun click(node: AccessibilityNodeInfo) {
            var current: AccessibilityNodeInfo? = node
            while (current != null) {
                val parent = current.parent
                val done = current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                current.recycle()
                if (done) { parent?.recycle(); return }
                current = parent
            }
            throw AssertionError("No clickable ancestor")
        }
        try {
            prefs.edit().putString("uri", tree.toString()).commit()
            context.startActivity(LegacyHistoryActivity.intent(context, "performance").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            click(waitNode("performance-fixture"))
            click(waitNode(context.getString(com.alipay.pi.R.string.legacy_history_show_chart)))
            waitNode(context.getString(com.alipay.pi.R.string.legacy_history_chart_summary, 0.01, 10.0 / 9000, 0f, 10f)).recycle()
            val samples = listOf(context.getString(com.alipay.pi.R.string.legacy_history_chart_sampled, 1003, 9000))
            val root = requireNotNull(automation.rootInActiveWindow)
            try {
                fun has(node: AccessibilityNodeInfo): Boolean {
                    if (node.text?.toString() in samples) return true
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        if (try { has(child) } finally { child.recycle() }) return true
                    }
                    return false
                }
                assertTrue("Sampling explanation is visible", has(root))
            } finally { root.recycle() }
        } finally {
            instrumentation.runOnMainSync {
                androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .filterIsInstance<LegacyHistoryActivity>().forEach { it.finish() }
            }
            prefs.edit().apply { if (previous == null) remove("uri") else putString("uri", previous) }.commit()
        }
    }
    @Test fun allPerformanceFilesRemainAvailableAfterPreviewLimit() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = context.getSharedPreferences("legacy_history_tree", Context.MODE_PRIVATE)
        val previous = prefs.getString("uri", null)
        val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-many-metrics")
        lateinit var model: LegacyHistoryViewModel
        fun waitUntil(condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000
            while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(condition())
        }
        try {
            prefs.edit().putString("uri", tree.toString()).commit()
            instrumentation.runOnMainSync { model = LegacyHistoryViewModel(context, history(context)); model.start("performance") }
            waitUntil { !model.state.value.loading && model.state.value.records.isNotEmpty() }
            instrumentation.runOnMainSync { model.open(model.state.value.records.single()) }
            waitUntil { !model.state.value.loading && model.state.value.detail != null }
            assertTrue(model.state.value.detail!!.getAsJsonArray("files").size() == 64)
            assertTrue(model.state.value.performanceFiles.size == 70 && "unrelated.txt" !in model.state.value.performanceFiles)
            instrumentation.runOnMainSync { model.openChart("metric69_app_1000_2000.csv") }
            waitUntil { !model.state.value.chartLoading && model.state.value.chart != null }
            assertTrue(model.state.value.chart!!.average == 3.0)
        } finally { prefs.edit().apply { if (previous == null) remove("uri") else putString("uri", previous) }.commit() }
    }
    @Test fun screenshotOpensAndClosesFromHistoryPage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = context.getSharedPreferences("legacy_history_tree", Context.MODE_PRIVATE)
        val previous = prefs.all.toMap()
        val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-many")
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun waitNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline) {
                val root = automation.rootInActiveWindow
                fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                    if (predicate(node)) return AccessibilityNodeInfo.obtain(node)
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        val found = try { find(child) } finally { child.recycle() }
                        if (found != null) return found
                    }
                    return null
                }
                val found = root?.let { try { find(it) } finally { it.recycle() } }
                if (found != null) return found
                Thread.sleep(50)
            }
            throw AssertionError("Expected history UI node was not found")
        }
        fun clickNode(node: AccessibilityNodeInfo) {
            var current: AccessibilityNodeInfo? = node
            while (current != null) {
                val next = current.parent
                val clicked = current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                current.recycle()
                if (clicked) { next?.recycle(); return }
                current = next
            }
            throw AssertionError("No clickable ancestor")
        }
        try {
            prefs.edit().putString("uri", tree.toString()).remove("write_enabled").commit()
            context.startActivity(LegacyHistoryActivity.intent(context, "replay").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            clickNode(waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.common_delete) })
            waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.legacy_history_delete_confirm, "fixture") }.recycle()
            clickNode(waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.common_delete) })
            waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.legacy_history_delete_permission) }.recycle()
            clickNode(waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.common_confirm) })
            clickNode(waitNode { it.text?.toString() == "fixture" })
            clickNode(waitNode { it.contentDescription?.toString() == "shot-0" })
            waitNode { it.contentDescription?.toString() == "shot-0" && !it.isClickable }.recycle()
            automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            waitNode { it.contentDescription?.toString() == "shot-0" && it.isClickable }.recycle()
            repeat(10) {
                val root = automation.rootInActiveWindow
                val scrollable = root?.findAccessibilityNodeInfosByViewId("android:id/content").orEmpty()
                scrollable.forEach { it.recycle() }; root?.recycle()
                automation.executeShellCommand("input swipe 500 1800 500 500 300").close()
                Thread.sleep(150)
            }
            clickNode(waitNode { it.text?.toString() == "›" })
            waitNode { it.contentDescription?.toString() == "shot-8" }.recycle()
            clickNode(waitNode { it.text?.toString() == "‹" })
            waitNode { it.text?.toString()?.contains("1–8 / 9") == true }.recycle()
            automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            waitNode { it.text?.toString() == "fixture" }.recycle()
            lateinit var previousActivity: android.app.Activity
            instrumentation.runOnMainSync {
                previousActivity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                    .single { it is LegacyHistoryActivity }
                previousActivity.finish()
            }
            val finishDeadline = System.currentTimeMillis() + 5_000
            while (!previousActivity.isDestroyed && System.currentTimeMillis() < finishDeadline) Thread.sleep(20)
            assertTrue(previousActivity.isDestroyed)
            val chartTree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-chart")
            prefs.edit().putString("uri", chartTree.toString()).commit()
            context.startActivity(LegacyHistoryActivity.intent(context, "performance").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            clickNode(waitNode { it.text?.toString() == "performance-fixture" })
            clickNode(waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.legacy_history_show_chart) })
            waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.legacy_history_chart_summary, 11.5, 16.0, -2f, 42f) }.recycle()
            val titleNode = waitNode { it.text?.toString() == "cpu_app_1000_2000.csv" }
            val bounds = android.graphics.Rect()
            titleNode.getBoundsInScreen(bounds)
            titleNode.recycle()
            automation.executeShellCommand("input tap 540 ${bounds.bottom + 100}").close()
            val candidates = listOf(Triple(0.0, 42f, "first"), Triple(0.5, -2f, "middle"), Triple(1.0, 8f, "last"))
                .map { context.getString(com.alipay.pi.R.string.legacy_history_chart_point, it.first, it.second, it.third) }
            waitNode { it.text?.toString() in candidates }.recycle()
            lateinit var chartActivity: android.app.Activity
            instrumentation.runOnMainSync {
                chartActivity = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).single { it is LegacyHistoryActivity }
                chartActivity.finish()
            }
            val chartFinishDeadline = System.currentTimeMillis() + 5_000
            while (!chartActivity.isDestroyed && System.currentTimeMillis() < chartFinishDeadline) Thread.sleep(20)
            assertTrue(chartActivity.isDestroyed)
            val manyTree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-many-metrics")
            prefs.edit().putString("uri", manyTree.toString()).commit()
            context.startActivity(LegacyHistoryActivity.intent(context, "performance").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            clickNode(waitNode { it.text?.toString() == "performance-fixture" })
            fun filter(value: String) {
                val input = waitNode { it.isEditable }
                val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
                assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                input.recycle()
            }
            filter("no-such-metric")
            waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.legacy_history_metric_no_match) }.recycle()
            filter("")
            waitNode { it.text?.toString() == "metric00_app_1000_2000.csv" }.recycle()
            filter("METRIC69")
            val last = waitNode { it.text?.toString() == "metric69_app_1000_2000.csv" }
            val lastBounds = android.graphics.Rect()
            last.getBoundsInScreen(lastBounds)
            last.recycle()
            clickNode(waitNode {
                val buttonBounds = android.graphics.Rect()
                it.getBoundsInScreen(buttonBounds)
                it.text?.toString() == context.getString(com.alipay.pi.R.string.legacy_history_show_chart) &&
                    buttonBounds.bottom <= lastBounds.top && lastBounds.top - buttonBounds.bottom < 150
            })
            repeat(2) { automation.executeShellCommand("input swipe 500 1650 500 400 150").close(); Thread.sleep(150) }
            waitNode { it.text?.toString() == context.getString(com.alipay.pi.R.string.legacy_history_chart_summary, 3.0, 3.0, 2f, 4f) }.recycle()
        } finally {
            automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            val editor = prefs.edit().clear()
            previous.forEach { (key, value) -> when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            } }
            editor.commit()
        }
    }

    @Test fun failedDetailRetryRemainsInDetailUntilBack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root")
        val folder = LegacyHistoryDocuments.Document("sample", "sample", true, null, null)
        val missing = LegacyHistoryDocuments.Document("missing", "device.json", false, null, null)
        val record = LegacyHistoryStore.Record("replay-test", "replay", tree, folder, listOf(missing), null, null)
        lateinit var model: LegacyHistoryViewModel
        instrumentation.runOnMainSync { model = LegacyHistoryViewModel(context, history(context)); model.open(record) }
        fun waitForError() {
            val deadline = System.currentTimeMillis() + 5_000
            while ((model.state.value.loading || !model.state.value.error) && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(model.state.value.error)
            assertTrue(model.state.value.openingDetail)
        }
        waitForError()
        instrumentation.runOnMainSync { model.retry() }
        waitForError()
        instrumentation.runOnMainSync { model.backToList() }
        assertFalse(model.state.value.error)
        assertFalse(model.state.value.openingDetail)
    }

    @Test fun screenshotPaginationResetsWhenReopened() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = context.getSharedPreferences("legacy_history_tree", Context.MODE_PRIVATE)
        val previous = prefs.getString("uri", null)
        val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-many")
        lateinit var model: LegacyHistoryViewModel
        fun waitUntil(condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10_000
            while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(condition())
        }
        try {
            prefs.edit().putString("uri", tree.toString()).commit()
            instrumentation.runOnMainSync { model = LegacyHistoryViewModel(context, history(context)); model.start("replay") }
            waitUntil { !model.state.value.loading && model.state.value.records.isNotEmpty() }
            val record = model.state.value.records.single()
            instrumentation.runOnMainSync { model.open(record) }
            waitUntil { !model.state.value.loading && model.state.value.detail != null }
            instrumentation.runOnMainSync { model.screenshotPage(8) }
            waitUntil { !model.state.value.loading && model.state.value.screenshotOffset == 8 }
            assertTrue(model.state.value.detail!!.getAsJsonArray("screenshots")[0].asJsonObject.get("index").asInt == 8)
            instrumentation.runOnMainSync { model.backToList(); model.open(record) }
            waitUntil { !model.state.value.loading && model.state.value.detail != null }
            assertTrue(model.state.value.screenshotOffset == 0)
            assertTrue(model.state.value.detail!!.getAsJsonArray("screenshots")[0].asJsonObject.get("index").asInt == 0)
        } finally {
            prefs.edit().apply { if (previous == null) remove("uri") else putString("uri", previous) }.commit()
        }
    }
}
