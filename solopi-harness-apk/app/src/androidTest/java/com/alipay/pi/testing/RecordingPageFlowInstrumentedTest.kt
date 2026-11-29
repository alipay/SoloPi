package com.alipay.pi.testing

import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.R
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbResult
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingPageFlowInstrumentedTest {
    @Test fun pageStartsSavesAndReplaysRecordedClick() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableRecordPage") == "1")
        val rawMode = args.getString("disposableRawPage") == "1"
        val systemSearch = args.getString("disposableSystemSearch") == "1"
        val keyboardTyping = args.getString("disposableKeyboardTyping") == "1"
        require(!keyboardTyping || systemSearch)
        val noAdbReplay = args.getString("disposableReplayWithoutAdb") == "1"
        val systemSettings = systemSearch || args.getString("disposableSystemSettings") == "1"
        val notificationStop = args.getString("disposableNotificationStop") == "1"
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val originalAdbServer = if (noAdbReplay) app.soloPiSettingsRepository.settingsFlow.first().adbServer else null
        val originalFloatingControls = app.soloPiSettingsRepository.settingsFlow.first().automationFloatingControls
        assertFalse(coordinator.state.value.isRecording || coordinator.state.value.hasDraft)
        val name = "record-page-${UUID.randomUUID()}"
        var caseId: String? = null
        var runId: String? = null
        var oldCaseId: String? = null
        var oldRunId: String? = null
        suspend fun shell(command: String) = (app.adbManager.executeShell(command) as AdbResult.Success).output.trim()
        fun act(root: AccessibilityNodeInfo?, label: String, action: Int, value: String? = null): Boolean {
            if (root == null) return false
            if ((root.text?.toString() == label || root.contentDescription?.toString() == label) && root.isVisibleToUser &&
                !(action == AccessibilityNodeInfo.ACTION_CLICK && root.isEditable)) {
                val bundle = value?.let { Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, it) } }
                if (root.performAction(action, bundle)) return true
                var parent = root.parent
                while (parent != null) {
                    val current = parent
                    try { if (current.performAction(action, bundle)) return true; parent = current.parent }
                    finally { current.recycle() }
                }
            }
            for (i in 0 until root.childCount) {
                val child = root.getChild(i) ?: continue
                try { if (act(child, label, action, value)) return true } finally { child.recycle() }
            }
            return false
        }
        suspend fun perform(label: String, action: Int = AccessibilityNodeInfo.ACTION_CLICK, value: String? = null, scroll: Boolean = false) = withTimeout(15_000) {
            android.util.Log.i("RecordingPageFixture", "waiting for $label")
            while (true) {
                val root = AccessibilityCoreService.instance?.rootInActiveWindow
                val done = try { act(root, label, action, value) } finally { root?.recycle() }
                if (done) { android.util.Log.i("RecordingPageFixture", "completed $label"); break }
                if (scroll) shell("input swipe 500 1200 500 750 400")
                delay(200)
            }
        }
        try {
            app.soloPiSettingsRepository.updateSetting { it.copy(automationFloatingControls = false) }
            withTimeout(20_000) { while (!app.adbManager.isLocalConnected) { app.adbManager.connect("127.0.0.1", port); if (!app.adbManager.isLocalConnected) delay(250) } }
            if (systemSettings) {
                shell("am force-stop com.android.settings.intelligence")
                shell("am force-stop com.android.settings")
            }
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            shell("settings put secure accessibility_enabled 1")
            withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            InstrumentationRegistry.getInstrumentation().startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            perform(app.getString(R.string.record_case_name), AccessibilityNodeInfo.ACTION_SET_TEXT, name)
            val target = if (systemSettings) "com.android.settings" else "com.alipay.pi.test"
            perform(app.getString(R.string.target_app_label))
            perform(app.getString(R.string.record_target_search), AccessibilityNodeInfo.ACTION_SET_TEXT, target)
            perform(target)
            if (rawMode) {
                perform(app.getString(R.string.record_mode_direct))
                perform(app.getString(R.string.record_raw_mode))
                perform(app.getString(R.string.test_report_close))
            }
            perform(app.getString(R.string.record_start), scroll = true)
            withTimeout(15_000) { while (!coordinator.state.value.isRecording || !coordinator.state.value.targetWindowObserved) delay(100) }
            assertFalse("Default direct recording must not enable floating controls", coordinator.state.value.floatingControlsEnabled)
            if (rawMode) {
                InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("rawPage", "READY") })
                withTimeout(20_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_gesture" }) delay(100) }
            } else {
                perform(if (systemSearch && android.os.Build.VERSION.SDK_INT <= 30) "Search settings"
                    else if (systemSearch) "Search Settings" else if (systemSettings) "Network & internet" else "multi-click-fixture",
                    scroll = systemSettings && !systemSearch)
                withTimeout(10_000) { while (coordinator.state.value.steps.none { it.toolName.startsWith("phone_click") }) delay(100) }
                if (systemSearch) {
                    withTimeout(10_000) { while (true) {
                        val root = AccessibilityCoreService.instance?.rootInActiveWindow
                        val ready = try { root?.packageName?.toString() == "com.android.settings.intelligence" &&
                            root.findAccessibilityNodeInfosByViewId("android:id/search_src_text").let { nodes ->
                                val focused = nodes.any { it.isFocused }; nodes.forEach { it.recycle() }; focused
                            } } finally { root?.recycle() }
                        if (ready) break
                        delay(100)
                    } }
                    delay(500)
                    if (keyboardTyping) {
                        assertEquals("com.android.inputmethod.latin/.LatinIME", shell("settings get secure default_input_method"))
                        assertTrue(shell("wm size").contains("1080x2400"))
                        withTimeout(10_000) { while (!shell("dumpsys input_method").contains("mInputShown=true")) delay(100) }
                        listOf(650 to 2015, 108 to 1850, 485 to 1690, 485 to 1690,
                            270 to 1690, 380 to 1690, 594 to 1690).forEach { (x, y) ->
                            shell("input tap $x $y")
                        }
                    } else shell("input text battery")
                    withTimeout(10_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_input_text" && it.arguments["text"] == "battery" }) delay(100) }
                    if (keyboardTyping) assertTrue(coordinator.state.value.steps.none {
                        it.toolName == "phone_open_app" && it.arguments["package_name"] == "com.android.inputmethod.latin"
                    })
                }
            }
            if (notificationStop) {
                val stale = Intent(app, DirectRecordingStopReceiver::class.java).setAction(DirectRecordingNotification.ACTION_STOP)
                    .putExtra(DirectRecordingNotification.EXTRA_ID, "stale-session")
                app.sendBroadcast(stale)
                delay(500)
                assertTrue(coordinator.state.value.isRecording)
                var action: android.app.PendingIntent? = null
                withTimeout(10_000) { while (action == null) {
                    action = app.getSystemService(android.app.NotificationManager::class.java).activeNotifications
                        .firstOrNull { it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.record_notification_title) }
                        ?.notification?.actions?.singleOrNull { it.title == app.getString(R.string.record_stop) }?.actionIntent
                    if (action == null) delay(100)
                } }
                requireNotNull(action).send()
            } else {
                app.startActivity(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                    .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                perform(app.getString(R.string.record_stop), scroll = true)
            }
            withTimeout(10_000) { while (coordinator.state.value.isRecording || !coordinator.state.value.hasDraft) delay(100) }
            if (notificationStop) withTimeout(10_000) { while (app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any {
                it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.record_notification_title)
            }) delay(100) }
            if (notificationStop) app.startActivity(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            perform(app.getString(R.string.common_save))
            withTimeout(10_000) { while (caseId == null) { caseId = deps.tests().getAllCases().singleOrNull { it.name == name }?.id; if (caseId == null) delay(100) } }
            if (systemSettings) app.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            else app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (AccessibilityCoreService.instance?.rootInActiveWindow?.let { root ->
                    try { root.packageName?.toString() != target } finally { root.recycle() }
                } != false) delay(100) }
            if (systemSettings) {
                withTimeout(10_000) { while (true) {
                    val initial = AccessibilityCoreService.instance?.rootInActiveWindow
                    val atMain = try {
                        val categories = initial?.findAccessibilityNodeInfosByText("Network & internet").orEmpty()
                        val details = initial?.findAccessibilityNodeInfosByText("Internet").orEmpty()
                        try { categories.any { it.text?.toString() == "Network & internet" && it.isVisibleToUser } &&
                            details.none { it.text?.toString() == "Internet" && it.isVisibleToUser } }
                        finally { categories.forEach { it.recycle() }; details.forEach { it.recycle() } }
                    } finally { initial?.recycle() }
                    if (atMain) break
                    delay(100)
                } }
            }
            if (rawMode) {
                shell("run-as com.alipay.pi.test touch files/solopi-raw-page-log")
                shell("logcat -c")
            }
            if (noAdbReplay) {
                app.soloPiSettingsRepository.updateSetting { it.copy(adbServer = "localhost:1") }
                withTimeout(5_000) {
                    do { app.adbManager.disconnect(); delay(100) } while (app.adbManager.isLocalConnected)
                }
                assertFalse("Replay must not use a local ADB connection", app.adbManager.isLocalConnected)
            }
            runId = withTimeout(60_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = rawMode)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            android.util.Log.i("RecordingPageFixture", "replay passed")
            if (systemSettings) {
                if (systemSearch) {
                    withTimeout(10_000) { while (true) {
                        val root = AccessibilityCoreService.instance?.rootInActiveWindow
                        val found = try { root?.packageName?.toString() == "com.android.settings.intelligence" &&
                            root.findAccessibilityNodeInfosByText("battery").let { nodes ->
                                val exists = nodes.any { it.text?.toString() == "battery" && it.isVisibleToUser }; nodes.forEach { it.recycle() }; exists
                            } } finally { root?.recycle() }
                        if (found) break
                        delay(100)
                    } }
                    val saved = requireNotNull(deps.tests().getCase(requireNotNull(caseId)))
                    val oldSteps = deps.tests().decodeSteps(saved.stepsJson).map {
                        it.copy(arguments = it.arguments - "recorded_foreground_transition")
                    }
                    oldCaseId = deps.tests().saveCase("old-$name", "", oldSteps, "com.android.settings")
                    app.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    withTimeout(10_000) { while (AccessibilityCoreService.instance?.rootInActiveWindow?.let { root ->
                            try { root.packageName?.toString() != "com.android.settings" } finally { root.recycle() }
                        } != false) delay(100) }
                    oldRunId = withTimeout(60_000) { deps.engine().runSingleCase(requireNotNull(oldCaseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                    if (noAdbReplay) assertFalse("Legacy replay must remain disconnected from local ADB", app.adbManager.isLocalConnected)
                    val oldReport = deps.tests().getReportsByRun(requireNotNull(oldRunId)).single()
                    assertEquals(oldReport.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, oldReport.status)
                    withTimeout(10_000) { while (true) {
                        val root = AccessibilityCoreService.instance?.rootInActiveWindow
                        val found = try { root?.packageName?.toString() == "com.android.settings.intelligence" &&
                            root.findAccessibilityNodeInfosByText("battery").let { nodes ->
                                val exists = nodes.any { it.text?.toString() == "battery" && it.isVisibleToUser }; nodes.forEach { it.recycle() }; exists
                            } } finally { root?.recycle() }
                        if (found) break
                        delay(100)
                    } }
                    val open = requireNotNull(deps.registry().getSkillById("builtin_phone_automation")).execute(
                        com.alipay.pi.skill.ToolCall("other-app", "phone_open_app", com.google.gson.JsonObject().apply {
                            addProperty("package_name", "com.android.settings")
                            addProperty("recorded_foreground_transition", true)
                        }))
                    assertTrue(open.content, !open.isError && com.google.gson.JsonParser.parseString(open.content).asJsonObject.get("success").asBoolean)
                    withTimeout(10_000) { while (AccessibilityCoreService.instance?.rootInActiveWindow?.let { root ->
                            try { root.packageName?.toString() != "com.android.settings" } finally { root.recycle() }
                        } != false) delay(100) }
                    val absent = requireNotNull(deps.registry().getSkillById("builtin_phone_automation")).execute(
                        com.alipay.pi.skill.ToolCall("absent-app", "phone_open_app", com.google.gson.JsonObject().apply {
                            addProperty("package_name", "com.android.settings.intelligence")
                        }))
                    assertTrue("An absent package without a launcher must not report success", absent.isError ||
                        runCatching { !com.google.gson.JsonParser.parseString(absent.content).asJsonObject.get("success").asBoolean }.getOrDefault(true))
                    return@runBlocking
                }
                val destinationLabel = if (android.os.Build.VERSION.SDK_INT <= 30) "Wi‑Fi" else "Internet"
                withTimeout(10_000) { while (true) {
                    val root = AccessibilityCoreService.instance?.rootInActiveWindow
                    val found = try { root?.findAccessibilityNodeInfosByText(destinationLabel)?.let { nodes ->
                        val exists = nodes.any { it.text?.toString() == destinationLabel && it.isVisibleToUser }; nodes.forEach { it.recycle() }; exists
                    } == true } finally { root?.recycle() }
                    if (found) break
                    delay(100)
                } }
                return@runBlocking
            }
            if (rawMode) {
                val events = shell("logcat -d -s SoloPiSyntheticGestureTiming:I '*:S'")
                assertTrue("Target did not receive DOWN", events.contains("action=0 "))
                assertTrue("Target did not receive UP", events.contains("action=1 "))
                return@runBlocking
            }
            val root = requireNotNull(AccessibilityCoreService.instance?.rootInActiveWindow)
            try { assertTrue(root.findAccessibilityNodeInfosByText("Clicked item 1: 1").isNotEmpty()) } finally { root.recycle() }
            val skill = requireNotNull(deps.registry().getSkillById("builtin_phone_automation"))
            suspend fun openAmbiguousFixture() {
                app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .putExtra("recorded_fallback_ambiguous", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                var previous: android.graphics.Rect? = null
                var stableChecks = 0
                withTimeout(10_000) { while (true) {
                    val tree = AccessibilityCoreService.instance?.rootInActiveWindow
                    val bounds = try { tree?.findAccessibilityNodeInfosByText("First target")?.let { nodes ->
                        try { nodes.singleOrNull()?.takeIf { it.isVisibleToUser }?.let { node -> android.graphics.Rect().also(node::getBoundsInScreen) } }
                        finally { nodes.forEach { it.recycle() } }
                    } } finally { tree?.recycle() }
                    stableChecks = if (bounds != null && bounds == previous) stableChecks + 1 else 0
                    previous = bounds
                    if (stableChecks >= 5) break
                    delay(150)
                } }
            }
            suspend fun clickRecorded(text: String): com.alipay.pi.skill.ToolResult = skill.execute(com.alipay.pi.skill.ToolCall("fixture", "phone_click_element",
                com.google.gson.JsonObject().apply {
                    addProperty("text", text); addProperty("desc", "shared recorded target")
                    addProperty("exact_text", true); addProperty("recorded_stable_fallback", true)
                }))
            if (args.getString("disposableAmbiguityOnly") != "1") {
                openAmbiguousFixture()
                val strict = clickRecorded("First target")
                assertFalse(strict.content, strict.isError)
                assertTrue(strict.content, com.google.gson.JsonParser.parseString(strict.content).asJsonObject.get("success").asBoolean)
                android.util.Log.i("RecordingPageFixture", "strict click passed")
            }
            openAmbiguousFixture()
            val ambiguous = clickRecorded("changed text")
            assertEquals("ambiguous_element", com.google.gson.JsonParser.parseString(ambiguous.content).asJsonObject.get("code").asString)
            val unchanged = requireNotNull(AccessibilityCoreService.instance?.rootInActiveWindow)
            try {
                assertTrue(unchanged.findAccessibilityNodeInfosByText("First target").isNotEmpty())
                assertTrue(unchanged.findAccessibilityNodeInfosByText("Second target").isNotEmpty())
            } finally { unchanged.recycle() }
        } finally {
            if (rawMode && app.adbManager.isLocalConnected) shell("run-as com.alipay.pi.test rm -f files/solopi-raw-page-log")
            if (coordinator.state.value.isRecording || coordinator.state.value.hasDraft) coordinator.discard()
            runId?.let { deps.tests().deleteRun(it) }
            oldRunId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            oldCaseId?.let { deps.tests().deleteCase(it) }
            app.adbManager.disconnect()
            originalAdbServer?.let { original -> app.soloPiSettingsRepository.updateSetting { it.copy(adbServer = original) } }
            app.soloPiSettingsRepository.updateSetting { it.copy(automationFloatingControls = originalFloatingControls) }
        }
    }
}
