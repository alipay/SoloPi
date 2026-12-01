package com.alipay.pi.testing

import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.ViewModelProvider
import com.alipay.pi.R
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PerformancePageFlowInstrumentedTest {
    @Test fun networkRestrictionRejectsNonLocalAdbConnection() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableNetworkRemote") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as com.alipay.pi.QwenPawApplication
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalAdbServer = app.soloPiSettingsRepository.settingsFlow.first().adbServer
        fun wifiState(): String = automation.executeShellCommand("settings get global wifi_on").use {
            java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes().toString(Charsets.UTF_8).trim() }
        }
        try {
            assertFalse(app.networkRestrictionController.state.value.active || app.networkRestrictionController.state.value.restorePending)
            app.soloPiSettingsRepository.updateSetting { it.copy(adbServer = "localhost:1") }
            app.adbManager.disconnect()
            app.adbManager.connect("10.0.2.2", 5555)
            assertTrue("Test requires a connected non-local ADB endpoint", app.adbManager.isConnected)
            assertFalse(app.adbManager.isLocalConnected)
            val before = wifiState()
            assertEquals("1", before)
            val result = app.networkRestrictionController.start(app.packageName, 5)
            assertFalse(result.active || result.restorePending)
            assertEquals("Local ADB is not connected", result.error)
            assertEquals(before, wifiState())
        } finally {
            app.adbManager.disconnect()
            app.soloPiSettingsRepository.updateSetting { it.copy(adbServer = originalAdbServer) }
        }
    }

    @Test fun pageStartsAndRestoresDeviceOfflineTest() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableNetworkPage") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as com.alipay.pi.QwenPawApplication
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val controller = app.networkRestrictionController
        val originalAdbServer = app.soloPiSettingsRepository.settingsFlow.first().adbServer
        assertFalse(controller.state.value.active || controller.state.value.restorePending)
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            if (node == null) return null
            if (predicate(node)) return AccessibilityNodeInfo.obtain(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { find(child, predicate)?.let { return it } } finally { child.recycle() }
            }
            return null
        }
        suspend fun click(label: String) = withTimeout(20_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val target = try { find(root) { it.text?.toString() == label && it.isVisibleToUser } } finally { root?.recycle() }
                val clicked = try {
                    var node = target
                    var done = false
                    while (node != null) {
                        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { done = true; break }
                        val parent = node.parent
                        if (node !== target) node.recycle()
                        node = parent
                    }
                    if (node != null && node !== target) node.recycle()
                    done
                } finally { target?.recycle() }
                if (clicked) break
                automation.executeShellCommand("input swipe 500 1500 500 850 350").use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
                delay(200)
            }
        }
        try {
            withTimeout(15_000) { while (!app.adbManager.isLocalConnected) { app.adbManager.connect("127.0.0.1", port); if (!app.adbManager.isLocalConnected) delay(200) } }
            val activity = instrumentation.startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "performance").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as com.alipay.pi.ui.MainActivity
            lateinit var model: com.alipay.pi.ui.performance.PerformanceViewModel
            instrumentation.runOnMainSync {
                model = ViewModelProvider(activity)[com.alipay.pi.ui.performance.PerformanceViewModel::class.java]
                model.setTargetPackage(app.packageName)
                model.setNetworkDuration(60)
            }
            click(app.getString(R.string.perf_setup_local_adb))
            withTimeout(10_000) { while (true) {
                val root = automation.rootInActiveWindow
                val field = try { find(root) { it.text?.toString()?.contains(app.getString(R.string.live_local_pair_port)) == true } }
                    finally { root?.recycle() }
                if (field != null) { field.recycle(); break }
                delay(100)
            } }
            click(app.getString(R.string.test_report_close))
            assertEquals(app.packageName, model.state.value.targetPackage)
            assertEquals(60, model.state.value.networkDurationSeconds)
            click(app.getString(R.string.perf_network_start))
            withTimeout(20_000) { while (!controller.state.value.active) delay(100) }
            assertEquals("device_global", controller.state.value.scope)
            click(app.getString(R.string.perf_network_stop))
            withTimeout(30_000) { while (controller.state.value.active || controller.state.value.restorePending) delay(100) }
            assertEquals("verified_restored", controller.state.value.verificationStatus)
            instrumentation.runOnMainSync {
                ViewModelProvider(activity)[com.alipay.pi.ui.performance.PerformanceViewModel::class.java].setNetworkDuration(5)
            }
            click(app.getString(R.string.perf_network_start))
            withTimeout(20_000) { while (!controller.state.value.active) delay(100) }
            withTimeout(30_000) { while (controller.state.value.active || controller.state.value.restorePending) delay(100) }
            assertEquals("duration_elapsed", controller.state.value.stopReason)
            assertEquals("verified_restored", controller.state.value.verificationStatus)
            withTimeout(10_000) {
                while ((model.state.value.networkMessage as? com.alipay.pi.ui.UiMessage.Resource)?.resId != R.string.perf_network_restored) delay(100)
            }
            if (args.getString("disposableNetworkFailure") == "1") {
                fun wifiState(): String = automation.executeShellCommand("settings get global wifi_on").use {
                    java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes().toString(Charsets.UTF_8).trim() }
                }
                val wifiBefore = wifiState()
                assertEquals("1", wifiBefore)
                app.soloPiSettingsRepository.updateSetting { it.copy(adbServer = "localhost:1") }
                withTimeout(5_000) { do { app.adbManager.disconnect(); delay(100) } while (app.adbManager.isLocalConnected) }
                val networkBefore = controller.state.value
                click(app.getString(R.string.perf_network_start))
                withTimeout(15_000) {
                    while (true) {
                        val root = automation.rootInActiveWindow
                        val guide = try { find(root) { it.text?.toString() == app.getString(R.string.setup_device_title) } }
                            finally { root?.recycle() }
                        if (guide != null) { guide.recycle(); break }
                        delay(100)
                    }
                }
                assertEquals(networkBefore, controller.state.value)
                assertFalse(controller.state.value.active || controller.state.value.restorePending)
                assertEquals(wifiBefore, wifiState())
                withTimeout(10_000) { while (model.state.value.networkBusy || model.state.value.networkMessage == null) delay(100) }
                assertEquals(R.string.perf_network_adb_unavailable,
                    (model.state.value.networkMessage as? com.alipay.pi.ui.UiMessage.Resource)?.resId)
                assertFalse(model.state.value.networkUnconfirmed)
            }
        } finally {
            if (controller.state.value.active || controller.state.value.restorePending) {
                NetworkRestrictionService.stop(app)
                withTimeout(30_000) { while (controller.state.value.active || controller.state.value.restorePending) delay(100) }
            }
            app.soloPiSettingsRepository.updateSetting { it.copy(adbServer = originalAdbServer) }
            app.adbManager.disconnect()
        }
    }

    @Test fun pageStartsAndStopsARealSamplingSession() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePerformancePage") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val dao = deps.database().performanceSessionDao()
        assertNull(dao.getRunning())
        val historyId = "history-${UUID.randomUUID()}"
        val historyName = "Hist-${UUID.randomUUID().toString().take(6)}"
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val missingMode = InstrumentationRegistry.getArguments().getString("disposableMissingMetrics")
        val chooseTarget = InstrumentationRegistry.getArguments().getString("disposableChooseTarget") == "1"
        val missingMetrics = missingMode == "1" || missingMode == "settings"
        val targetPackage = when { chooseTarget -> "com.android.settings"; missingMode == "1" -> "org.example.missing"; missingMode == "settings" -> "com.android.settings"; else -> app.packageName }
        if (missingMetrics) (app as com.alipay.pi.QwenPawApplication).adbManager.disconnect()
        var id: String? = null
        fun setEditable(root: AccessibilityNodeInfo?, index: Int, value: String): Boolean {
            var found = 0
            fun visit(node: AccessibilityNodeInfo): Boolean {
                if (node.isEditable && found++ == index) return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) })
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    try { if (visit(child)) return true } finally { child.recycle() }
                }
                return false
            }
            return root != null && visit(root)
        }
        fun click(node: AccessibilityNodeInfo?, label: String): Boolean {
            if (node == null) return false
            if (node.isVisibleToUser && !node.isEditable &&
                (node.text?.toString() == label || node.contentDescription?.toString() == label)) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                var parent = node.parent
                while (parent != null) {
                    val current = parent
                    try { if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true; parent = current.parent }
                    finally { current.recycle() }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { if (click(child, label)) return true } finally { child.recycle() }
            }
            return false
        }
        fun scrollDown(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            if (node.isScrollable && node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)) return true
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { if (scrollDown(child)) return true } finally { child.recycle() }
            }
            return false
        }
        suspend fun scrollPageDown() {
            val root = automation.rootInActiveWindow
            val scrolled = try { scrollDown(root) } finally { root?.recycle() }
            if (!scrolled) {
                val screen = app.resources.displayMetrics
                val x = screen.widthPixels / 8
                val upper = screen.heightPixels * 2 / 5
                val lower = screen.heightPixels * 4 / 5
                automation.executeShellCommand("input swipe $x $lower $x $upper 350").use {
                    java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() }
                }
            }
            delay(250)
        }
        suspend fun action(label: String, scrollToFind: Boolean = true) = withTimeout(20_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val done = try { click(root, label) } finally { root?.recycle() }
                if (done) break
                if (scrollToFind) scrollPageDown() else delay(100)
            }
        }
        try {
            dao.upsert(com.alipay.pi.data.db.PerformanceSessionEntity(id = historyId, name = historyName,
                targetPackage = app.packageName, status = "completed", sampleCount = 987, sampleIntervalMs = 1000))
            val activity = instrumentation.startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "performance").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as com.alipay.pi.ui.MainActivity
            lateinit var model: com.alipay.pi.ui.performance.PerformanceViewModel
            instrumentation.runOnMainSync {
                model = ViewModelProvider(activity)[com.alipay.pi.ui.performance.PerformanceViewModel::class.java]
            }
            withTimeout(15_000) {
                while (true) {
                    val root = automation.rootInActiveWindow
                    val done = try { setEditable(root, 0, "page-${UUID.randomUUID()}") }
                    finally { root?.recycle() }
                    if (done) break
                    delay(250)
                }
            }
            if (targetPackage == "com.android.settings") {
                android.util.Log.i("PerfPageFixture", "opening picker")
                action(app.getString(R.string.perf_choose_target))
                android.util.Log.i("PerfPageFixture", "picker opened")
                withTimeout(15_000) { while (true) {
                    val root = automation.rootInActiveWindow
                    val done = try { setEditable(root, 0, targetPackage) } finally { root?.recycle() }
                    if (done) break
                    delay(100)
                } }
                android.util.Log.i("PerfPageFixture", "picker query entered")
                action(targetPackage)
            } else {
                instrumentation.runOnMainSync { model.setTargetPackage(targetPackage) }
            }
            android.util.Log.i("PerfPageFixture", "fields entered")
            action(app.getString(R.string.perf_start_collection), scrollToFind = false)
            android.util.Log.i("PerfPageFixture", "start clicked")
            withTimeout(20_000) { while (id == null) { id = dao.getRunning()?.id; if (id == null) delay(250) } }
            assertEquals(targetPackage, dao.getById(requireNotNull(id))?.targetPackage)
            android.util.Log.i("PerfPageFixture", "session running")
            withTimeout(20_000) { while (deps.database().performanceSampleDao().getBySession(requireNotNull(id)).isEmpty()) delay(250) }
            android.util.Log.i("PerfPageFixture", "sample recorded")
            if (InstrumentationRegistry.getArguments().getString("disposablePerformanceSwitch") == "1") {
                withTimeout(10_000) { while (model.state.value.selectedSessionId != id || model.state.value.snapshots.isEmpty()) delay(100) }
                app.startActivity(Intent(app, com.alipay.pi.ui.MainActivity::class.java).putExtra("nav_tab", "chat")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                delay(1000)
                val cached = model.state.value.snapshots.size
                val before = deps.database().performanceSampleDao().getBySession(requireNotNull(id)).size
                withTimeout(20_000) { while (deps.database().performanceSampleDao().getBySession(requireNotNull(id)).size <= before) delay(250) }
                assertEquals("Offscreen page should stop rereading samples", cached, model.state.value.snapshots.size)
                val actual = deps.database().performanceSampleDao().getBySession(requireNotNull(id)).size
                app.startActivity(Intent(app, com.alipay.pi.ui.MainActivity::class.java).putExtra("nav_tab", "performance")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                withTimeout(15_000) { while (model.state.value.snapshots.size < actual) delay(100) }
            }
            if (missingMetrics) {
                val hint = app.getString(R.string.perf_other_app_adb_hint)
                fun findHint(node: AccessibilityNodeInfo?): Boolean {
                    if (node == null) return false
                    if (node.text?.toString()?.contains(hint) == true && node.isVisibleToUser) return true
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        try { if (findHint(child)) return true } finally { child.recycle() }
                    }
                    return false
                }
                withTimeout(15_000) {
                    while (true) {
                        val root = automation.rootInActiveWindow
                        val found = try { findHint(root) } finally { root?.recycle() }
                        if (found) break
                        automation.executeShellCommand("input swipe 500 1500 500 850 350").use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
                        delay(250)
                    }
                }
                action(app.getString(R.string.perf_setup_local_adb))
                fun hasPairingPort(node: AccessibilityNodeInfo?): Boolean {
                    if (node == null) return false
                    if (node.text?.toString()?.contains(app.getString(R.string.live_local_pair_port)) == true) return true
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i) ?: continue
                        try { if (hasPairingPort(child)) return true } finally { child.recycle() }
                    }
                    return false
                }
                withTimeout(10_000) {
                    while (true) {
                        val root = automation.rootInActiveWindow
                        val found = try { hasPairingPort(root) } finally { root?.recycle() }
                        if (found) break
                        delay(250)
                    }
                }
                if (InstrumentationRegistry.getArguments().getString("disposableInvalidPort") == "1") {
                    withTimeout(10_000) {
                        while (true) {
                            val root = automation.rootInActiveWindow
                            val entered = try { setEditable(root, 2, "1") } finally { root?.recycle() }
                            if (entered) break
                            automation.executeShellCommand("input swipe 500 1300 500 700 350").use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
                            delay(250)
                        }
                    }
                    android.util.Log.i("PerfPageFixture", "port entered")
                    action(app.getString(R.string.live_connect_local))
                    android.util.Log.i("PerfPageFixture", "connect clicked")
                    val failure = app.getString(R.string.live_local_connect_failed)
                    fun hasFailure(node: AccessibilityNodeInfo?): Boolean {
                        if (node == null) return false
                        if (node.text?.toString()?.contains(failure) == true) return true
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i) ?: continue
                            try { if (hasFailure(child)) return true } finally { child.recycle() }
                        }
                        return false
                    }
                    withTimeout(15_000) {
                        while (true) {
                            val root = automation.rootInActiveWindow
                            val found = try { hasFailure(root) } finally { root?.recycle() }
                            if (found) break
                            delay(100)
                        }
                    }
                }
                action(app.getString(R.string.test_report_close))
                assertEquals("running", dao.getById(requireNotNull(id))?.status)
            }
            action(historyName)
            withTimeout(5_000) {
                while (model.state.value.selectedSession?.id != historyId) delay(100)
            }
            assertEquals(987, model.state.value.selectedSession?.sampleCount)
            val initialCount = requireNotNull(dao.getById(requireNotNull(id))).sampleCount
            withTimeout(15_000) { while ((dao.getById(requireNotNull(id))?.sampleCount ?: 0) <= initialCount) delay(250) }
            assertEquals(historyId, model.state.value.selectedSessionId)

            withTimeout(5_000) {
                while (true) {
                    val root = automation.rootInActiveWindow
                    val stopped = try { click(root, app.getString(R.string.perf_stop_collection)) }
                        finally { root?.recycle() }
                    if (stopped) break
                    delay(100)
                }
            }
            android.util.Log.i("PerfPageFixture", "stop clicked")
            withTimeout(20_000) { while (dao.getById(requireNotNull(id))?.status != "completed") delay(250) }
        } finally {
            id?.let { session ->
                if (dao.getRunning()?.id == session) deps.workflow().executeProtected("solopi://startaction/performance?action=stop&sessionId=$session")
                dao.delete(session)
            }
            dao.delete(historyId)
        }
    }
}
