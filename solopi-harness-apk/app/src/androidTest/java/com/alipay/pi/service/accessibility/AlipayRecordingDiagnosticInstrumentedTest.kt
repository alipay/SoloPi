package com.alipay.pi.service.accessibility

import android.app.AlertDialog
import android.app.UiAutomation
import android.view.View
import android.widget.ListView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.testing.RecordingStartResult
import com.alipay.pi.testing.RecordingNodeSelectionPolicy
import com.alipay.pi.testing.ReplayOptions
import com.alipay.pi.data.model.TestStatus
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in diagnostic: opens only the user-requested Alipay service entry. */
@RunWith(AndroidJUnit4::class)
class AlipayRecordingDiagnosticInstrumentedTest {
    @Test fun selectedEntryActuallyOpens() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("diagnoseAlipayEntry") == "1")
        val context = instrumentation.targetContext.applicationContext
        val deps = EntryPointAccessors.fromApplication(context, PhoneGateTestEntryPoint::class.java)
        val service = withTimeout(30_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        val coordinator = deps.recording()
        val settings = deps.soloPiSettings()
        val previous = settings.settingsFlow.first().automationFloatingControls
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        var started = false
        var temporaryCase: String? = null
        var temporaryRun: String? = null
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue("Could not start a fresh diagnostic recording", coordinator.startTarget("com.eg.android.AlipayGphone", "diagnostic", null) == RecordingStartResult.STARTED)
            started = true
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val blockerField = RecordingActionOverlay::class.java.getDeclaredField("touchBlocker").apply { isAccessible = true }
            val overlay = withTimeout(10_000) { while (overlayField.get(service)?.let { blockerField.get(it) } == null) delay(50); requireNotNull(overlayField.get(service)) }
            var diagnostic = "snapshot_unavailable"
            val target = kotlinx.coroutines.withTimeoutOrNull(20_000) {
                while (true) {
                    val snapshot = RecordingNodeTreeSnapshot.captureActive(service, "com.eg.android.AlipayGphone")
                    val entry = snapshot?.nodes?.firstOrNull { (it.text == "手机营业厅" || it.description == "手机营业厅") && it.visible && it.bounds.valid }
                    diagnostic = if (snapshot == null) "snapshot_unavailable" else if (entry == null) "entry_unavailable" else "entry_not_selectable"
                    if (entry != null) {
                        val x = (entry.bounds.left + entry.bounds.right) / 2
                        val y = (entry.bounds.top + entry.bounds.bottom) / 2
                        val selection = RecordingNodeSelectionPolicy.selectForMenu(snapshot.nodes, x, y)
                        diagnostic = if (selection == null) "selection_unavailable" else if (selection.onlyScrollable) "scroll_only" else "selectable"
                        if (selection?.onlyScrollable == false) return@withTimeoutOrNull Triple(x, y, snapshot.windowId)
                    }
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            } ?: throw AssertionError("Target unavailable: $diagnostic")
            if (InstrumentationRegistry.getArguments().getString("diagnoseSemanticClick") == "1") {
                val root = requireNotNull(service.rootInActiveWindow)
                val matches = root.findAccessibilityNodeInfosByText("手机营业厅")
                val node = matches.firstOrNull { it.text?.toString() == "手机营业厅" || it.contentDescription?.toString() == "手机营业厅" }
                var current = node?.let { android.view.accessibility.AccessibilityNodeInfo.obtain(it) }
                var accepted = false
                try {
                    for (depth in 0 until 30) {
                        val candidate = current ?: break
                        if (candidate.isClickable && candidate.isEnabled && candidate.isVisibleToUser && !candidate.isPassword) {
                            accepted = candidate.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                            break
                        }
                        val parent = candidate.parent
                        candidate.recycle()
                        current = parent
                    }
                } finally { current?.recycle(); matches.forEach { it.recycle() }; root.recycle() }
                assertTrue("No clickable ancestor accepted the semantic action", accepted)
                withTimeout(20_000) {
                    while (true) {
                        val snapshot = RecordingNodeTreeSnapshot.captureActive(service, "com.eg.android.AlipayGphone")
                        if (snapshot != null && (snapshot.windowId != target.third || snapshot.nodes.none { (it.text == "手机营业厅" || it.description == "手机营业厅") && it.visible && it.bounds.contains(target.first, target.second) })) break
                        delay(100)
                    }
                }
                return@runBlocking
            }
            withTimeout(10_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50) }
            automation.executeShellCommand("input tap ${target.first} ${target.second}").use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() } }
            val menu = withTimeout(15_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val items = menu.window!!.decorView.findViewWithTag<ListView>("recording_action_items")
                items.performItemClick(items.getChildAt(0), 0, items.adapter.getItemId(0))
            }
            withTimeout(20_000) {
                while (coordinator.state.value.steps.none { it.toolName == "phone_click_element_at" } && coordinator.state.value.isRecording && !coordinator.state.value.isPaused) delay(50)
            }
            assertTrue("The click was not recorded as successful", coordinator.state.value.steps.any { it.toolName == "phone_click_element_at" })
            withTimeout(20_000) {
                while (true) {
                    val snapshot = RecordingNodeTreeSnapshot.captureActive(service, "com.eg.android.AlipayGphone")
                    if (snapshot != null && (snapshot.windowId != target.third || snapshot.nodes.none { (it.text == "手机营业厅" || it.description == "手机营业厅") && it.visible && it.bounds.contains(target.first, target.second) })) break
                    delay(100)
                }
            }
            if (InstrumentationRegistry.getArguments().getString("diagnoseAlipayReplay") == "1") {
                val click = coordinator.state.value.steps.single { it.toolName == "phone_click_element_at" }
                coordinator.stopAndAwait()
                automation.executeShellCommand("input keyevent KEYCODE_BACK").use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() } }
                withTimeout(20_000) {
                    while (RecordingNodeTreeSnapshot.captureActive(service, "com.eg.android.AlipayGphone")?.nodes?.none {
                        (it.text == "手机营业厅" || it.description == "手机营业厅") && it.visible && it.bounds.contains(target.first, target.second)
                    } != false) delay(100)
                }
                temporaryCase = deps.tests().saveCase("temporary diagnostic", "", listOf(click), targetPackage = "com.eg.android.AlipayGphone")
                temporaryRun = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(temporaryCase), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                val report = deps.tests().getReportsByRun(requireNotNull(temporaryRun)).single()
                assertTrue("Replay failed", report.status == TestStatus.PASSED)
                withTimeout(20_000) {
                    while (true) {
                        val snapshot = RecordingNodeTreeSnapshot.captureActive(service, "com.eg.android.AlipayGphone")
                        if (snapshot != null && (snapshot.windowId != target.third || snapshot.nodes.none { (it.text == "手机营业厅" || it.description == "手机营业厅") && it.visible && it.bounds.contains(target.first, target.second) })) break
                        delay(100)
                    }
                }
            }
        } finally {
            if (started) coordinator.discard()
            temporaryRun?.let { deps.tests().deleteRun(it) }
            temporaryCase?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = previous) }
        }
    }
}
