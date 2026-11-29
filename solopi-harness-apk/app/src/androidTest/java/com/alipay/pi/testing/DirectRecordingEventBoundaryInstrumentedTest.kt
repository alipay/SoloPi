package com.alipay.pi.testing

import android.os.SystemClock
import android.app.UiAutomation
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.data.model.TestStatus
import dagger.hilt.android.EntryPointAccessors
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay

@RunWith(AndroidJUnit4::class)
class DirectRecordingEventBoundaryInstrumentedTest {
    @Test fun startTargetCanConfirmActiveWindowWithoutItsOwnWindowEvent() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("pollRecordingTarget") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = automation.executeShellCommand(command).use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        }
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
        shell("settings put secure accessibility_enabled 1")
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        // This coordinator is not the service's injected coordinator, so it receives no window events.
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        try {
            assertEquals(RecordingStartResult.STARTED, coordinator.startTarget("com.alipay.pi.test", null, null))
            assertTrue(coordinator.state.value.targetWindowObserved)
            assertEquals("com.alipay.pi.test", coordinator.state.value.currentPackage)
        } finally { coordinator.discard() }
        instrumentation.startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        withTimeout(10_000) {
            while (true) {
                val root = AccessibilityCoreService.instance?.rootInActiveWindow
                val isController = try { root?.packageName?.toString() == app.packageName } finally { root?.recycle() }
                if (isController) break
                delay(50)
            }
        }
        val blockedContext = object : ContextWrapper(app) { override fun startActivity(intent: Intent) = Unit }
        val blocked = DirectRecordingCoordinator(blockedContext, TestOperationGate(), app.adbManager)
        try {
            assertEquals(RecordingStartResult.LAUNCH_UNCONFIRMED, blocked.startTarget("com.alipay.pi.test", null, null))
            assertFalse(blocked.state.value.isRecording)
        } finally { blocked.discard() }
    }
    @Test fun discardWaitsForManualActionAndDoesNotDiscardReplacement() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        assertTrue(coordinator.start(targetPackage = "com.example.target"))
        val expected = coordinator.state.value
        val id = requireNotNull(expected.recordingId)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            assertTrue(coordinator.beginManualAction(id))
            val action = async(Dispatchers.Default) {
                coordinator.dispatchManualAction(id, com.alipay.pi.data.model.TestStep(toolName = "phone_press_back"),
                    settle = { true }, dispatch = { entered.complete(Unit); release.await(); ManualDispatchResult.SUCCESS })
            }
            withTimeout(5_000) { entered.await() }
            val discarding = async(Dispatchers.Default) { coordinator.discardAndAwait(expected) }
            delay(100)
            assertFalse(discarding.isCompleted)
            release.complete(Unit)
            assertEquals(ManualDispatchResult.SUCCESS, withTimeout(5_000) { action.await() })
            assertTrue(withTimeout(5_000) { discarding.await() })
            assertFalse(coordinator.state.value.isRecording)
            assertTrue(coordinator.start(targetPackage = "com.example.replacement"))
            assertFalse(coordinator.discardAndAwait(expected))
            assertEquals("com.example.replacement", coordinator.state.value.targetPackage)
            assertTrue(coordinator.state.value.isRecording)
        } finally { release.complete(Unit); coordinator.discard() }
    }
    @Test fun uncertainManualActionPausesAndRetainsDraftUntilResume() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        assertTrue(coordinator.start(targetPackage = "com.example.target", floatingControlsEnabled = true))
        val id = requireNotNull(coordinator.state.value.recordingId)
        val step = com.alipay.pi.data.model.TestStep(toolName = "phone_press_back")
        try {
            assertTrue(coordinator.beginManualAction(id))
            assertEquals(ManualDispatchResult.UNCERTAIN, coordinator.dispatchManualAction(id, step, settle = { true }, dispatch = { ManualDispatchResult.UNCERTAIN }))
            assertTrue(coordinator.state.value.isRecording && coordinator.state.value.isPaused && coordinator.state.value.recordingId == id)
            assertTrue(coordinator.state.value.steps.isEmpty())
            assertTrue(coordinator.resumeRecording(id))
            assertFalse(coordinator.state.value.isPaused)
            assertTrue(coordinator.beginManualAction(id))
            assertEquals(ManualDispatchResult.UNCERTAIN, coordinator.dispatchManualAction(id, step, settle = { false }, dispatch = { ManualDispatchResult.SUCCESS }))
            assertTrue(coordinator.state.value.isRecording && coordinator.state.value.isPaused)
            assertEquals(1, coordinator.state.value.steps.size)
            assertTrue(coordinator.resumeRecording(id))
            assertTrue(coordinator.beginManualAction(id))
            assertTrue(coordinator.finishManualAction(id, null))
        } finally { coordinator.discard() }
    }
    @Test fun systemTextChangeOverLimitStopsRecordingWithoutTruncation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val context = object : ContextWrapper(app) { override fun getPackageName() = "com.example.controller" }
        val coordinator = DirectRecordingCoordinator(context, TestOperationGate(), app.adbManager)
        val activity = instrumentation.startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        lateinit var editor: android.widget.EditText
        try {
            instrumentation.runOnMainSync {
                editor = android.widget.EditText(activity)
                activity.setContentView(editor)
                editor.requestFocus()
            }
            instrumentation.waitForIdleSync()
            assertTrue(coordinator.start(targetPackage = app.packageName))
            val event = automation.executeAndWaitForEvent({
                instrumentation.runOnMainSync {
                    editor.setText("x".repeat(4001))
                    editor.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)
                }
            }, { it.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && it.packageName?.toString() == app.packageName }, 5000)
            try { coordinator.onAccessibilityEvent(event) } finally { event.recycle() }
            assertFalse(coordinator.state.value.isRecording)
            assertTrue(coordinator.state.value.inputTooLong)
            assertTrue(coordinator.state.value.hasDraft)
            assertTrue(coordinator.state.value.steps.none { it.toolName == "phone_input_text" })
        } finally {
            coordinator.discard()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
    @Test fun pendingStopCannotStopAReplacementRecording() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        assertTrue(coordinator.start(targetPackage = "com.example.target", rawTouchMode = true))
        val oldId = coordinator.state.value.recordingId
        val closed = CountDownLatch(1)
        val input = object : RawTouchEventStream.Input {
            override fun readLine(): String { closed.await(5, TimeUnit.SECONDS); throw java.io.EOFException() }
            override fun close() { closed.countDown() }
        }
        val stream = RawTouchEventStream.startForTest(input, RawTouchParser("/dev/input/event3", 0..100, 0..100, 101, 101, 0)) { }
        DirectRecordingCoordinator::class.java.getDeclaredField("rawStream").apply { isAccessible = true }.set(coordinator, stream)
        try {
            val stopping = async(Dispatchers.Default) { coordinator.stopAndAwait(oldId) }
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            coordinator.discard()
            assertTrue(coordinator.start(targetPackage = "com.example.replacement"))
            withTimeout(3_000) { stopping.await() }
            assertTrue(coordinator.state.value.isRecording)
            assertEquals("com.example.replacement", coordinator.state.value.targetPackage)
        } finally { coordinator.discard() }
    }

    @Test fun normalStopWaitsForCompletedTouchAlreadyQueuedForSafetyCheck() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        assertTrue(coordinator.start(targetPackage = "com.example.target", rawTouchMode = true))
        val id = coordinator.state.value.recordingId
        val sessionField = DirectRecordingCoordinator::class.java.getDeclaredField("session").apply { isAccessible = true }
        val session = sessionField.get(coordinator) as DirectRecordingSession
        val delivered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val lines = listOf(
            "[ 1.000000] EV_ABS ABS_MT_TRACKING_ID 00000001",
            "[ 1.001000] EV_ABS ABS_MT_POSITION_X 0000000a",
            "[ 1.002000] EV_ABS ABS_MT_POSITION_Y 00000014",
            "[ 1.003000] EV_SYN SYN_REPORT 00000000",
            "[ 1.004000] EV_ABS ABS_MT_TRACKING_ID ffffffff",
            "[ 1.005000] EV_SYN SYN_REPORT 00000000"
        ).iterator()
        val input = object : RawTouchEventStream.Input {
            override fun readLine(): String {
                if (lines.hasNext()) return lines.next()
                closed.await(5, TimeUnit.SECONDS)
                throw java.io.EOFException()
            }
            override fun close() { closed.countDown() }
        }
        val stream = RawTouchEventStream.startForTest(input, RawTouchParser("/dev/input/event3", 0..100, 0..100, 101, 101, 0)) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                session.appendRaw(com.alipay.pi.data.model.TestStep(toolName = "phone_click", arguments = mapOf("x" to 10, "y" to 20)), id)
            }, 250L)
            delivered.countDown()
        }
        val field = DirectRecordingCoordinator::class.java.getDeclaredField("rawStream").apply { isAccessible = true }
        field.set(coordinator, stream)
        try {
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
            assertTrue(coordinator.state.value.steps.isEmpty())
            withTimeout(3_000) { coordinator.stopAndAwait(id) }
            assertFalse(coordinator.state.value.isRecording)
            assertEquals("phone_click", coordinator.state.value.steps.single().toolName)
        } finally { coordinator.discard() }
    }

    @Test fun recordsVirtualMultiTouchAndReplaysSavedCase() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableMultiRecording") == "1")
        val fastStop = args.getString("fastStop") == "1"
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = dependencies.recording()
        var caseId: String? = null
        var runId: String? = null
        try {
            app.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
            withTimeout(10_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", port)
                    if (!app.adbManager.isLocalConnected) delay(200)
                }
            }
            app.adbManager.executeShell("run-as com.alipay.pi.test touch files/solopi-multitouch-record-fixture")
            if (fastStop) app.adbManager.executeShell("rm -f /data/local/tmp/solopi-fast-stop-ready")
            app.adbManager.executeShell("settings delete secure enabled_accessibility_services")
            app.adbManager.executeShell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            app.adbManager.executeShell("settings put secure accessibility_enabled 1")
            withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            assertEquals(RecordingStartResult.STARTED,
                coordinator.startTarget("com.alipay.pi.test", "multi-touch fixture", null, rawTouchMode = true, rawMultiTouchMode = true))
            instrumentation.sendStatus(1, android.os.Bundle().apply { putString("multiRecording", "READY") })
            if (fastStop) {
                withTimeout(30_000) {
                    while (app.adbManager.executeShell("test -f /data/local/tmp/solopi-fast-stop-ready") !is com.alipay.pi.service.adb.AdbResult.Success) delay(10)
                }
                assertTrue("Gesture callback ran before fast stop", coordinator.state.value.steps.none { it.toolName == "phone_recorded_multi_touch" })
                coordinator.stopAndAwait(coordinator.state.value.recordingId)
            } else {
                withTimeout(30_000) {
                    while (coordinator.state.value.steps.none { it.toolName == "phone_recorded_multi_touch" }) {
                        check(coordinator.state.value.isRecording) { "Recording stopped before multi-touch step" }
                        delay(50)
                    }
                }
                coordinator.stop()
            }
            val step = coordinator.state.value.steps.single { it.toolName == "phone_recorded_multi_touch" }
            val display = requireNotNull(step.recordedDisplay)
            val samples = requireNotNull(RecordedMultiTouchCodec.decode(com.google.gson.Gson().toJsonTree(step.arguments["plan"]),
                requireNotNull(display.width), requireNotNull(display.height)))
            assertTrue("Local ADB disconnected after recording", app.adbManager.isLocalConnected)
            val dump = app.adbManager.executeShell("dumpsys activity activities") as? com.alipay.pi.service.adb.AdbResult.Success
            assertTrue("Foreground activity unavailable after recording", dump != null && LocalGestureReplay.foregroundPackage(dump.output) == "com.alipay.pi.test")
            val probe = LiveActivityProbe.open(app, app.adbManager, "com.alipay.pi.test")
            try { assertTrue("Activity probe unavailable after recording", probe.current() != null) } finally { probe.close() }
            val direct = LocalBatchGestureReplay(app, app.adbManager).executeMulti(samples)
            assertTrue("Captured plan failed in local replay: $direct", direct.completed && direct.releaseConfirmed)
            caseId = dependencies.tests().saveCase("multi-touch recorded fixture", "", listOf(step), "com.alipay.pi.test")
            runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
            val report = dependencies.tests().getReportsByRun(runId).single()
            assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
        } finally {
            coordinator.discard()
            runId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
            app.adbManager.executeShell("run-as com.alipay.pi.test rm -f files/solopi-multitouch-record-fixture")
            if (fastStop) app.adbManager.executeShell("rm -f /data/local/tmp/solopi-fast-stop-ready")
            app.adbManager.disconnect()
        }
    }

    @Test fun recordedLongClickReplaysAfterResolutionChange() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableGeometryReplay") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        var caseId: String? = null
        var runId: String? = null
        fun shell(command: String) = automation.executeShellCommand(command).use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        }
        fun launchFixture() = app.startActivity(Intent()
            .setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun target(): AccessibilityNodeInfo = withTimeout(10_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val nodes = root?.findAccessibilityNodeInfosByText("geometry-target").orEmpty()
                val found = nodes.firstOrNull { it.text?.toString() == "geometry-target" && it.isLongClickable }
                nodes.filter { it !== found }.forEach { it.recycle() }; root?.recycle()
                if (found != null) return@withTimeout found
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        try {
            app.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            shell("settings put secure accessibility_enabled 1")
            withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            shell("touch /data/local/tmp/solopi-geometry-replay-fixture")
            launchFixture()
            val initial = target(); initial.recycle()
            assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
            automation.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED && event.packageName?.toString() == "com.alipay.pi.test") coordinator.onAccessibilityEvent(event)
            }
            delay(30)
            val node = target()
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)); node.recycle()
            withTimeout(5_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_long_click" }) delay(25) }
            automation.setOnAccessibilityEventListener(null)
            coordinator.stop()
            val step = coordinator.state.value.steps.single { it.toolName == "phone_long_click" }
            val source = requireNotNull(step.recordedDisplay)
            val newWidth = requireNotNull(source.width) * 2 / 3
            val newHeight = requireNotNull(source.height) * 2 / 3
            caseId = dependencies.tests().saveCase("geometry replay fixture", "", coordinator.state.value.steps, "com.alipay.pi.test")
            app.adbManager.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(app.adbManager.isLocalConnected)
            shell("wm size ${newWidth}x$newHeight")
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            withTimeout(10_000) {
                while (true) {
                    @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
                    if (metrics.widthPixels == newWidth && metrics.heightPixels == newHeight) break
                    delay(50)
                }
            }
            launchFixture()
            val replayTarget = target()
            val bounds = Rect().also(replayTarget::getBoundsInScreen); replayTarget.recycle()
            val mapped = RecordedDisplayMapper.map(step, com.alipay.pi.data.model.RecordedDisplay(newWidth, newHeight, source.rotation)).getOrThrow()
            assertFalse("original point must miss the resized target", bounds.contains(step.arguments["x"] as Int, step.arguments["y"] as Int))
            assertTrue("mapped point must lie inside the resized target", bounds.contains(mapped.arguments["x"] as Int, mapped.arguments["y"] as Int))
            runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
            val report = dependencies.tests().getReportsByRun(runId).single()
            assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            val root = requireNotNull(automation.rootInActiveWindow)
            val status = root.findAccessibilityNodeInfosByText("geometry-long-clicked")
            assertTrue("resized target must receive the replayed long click", status.any { it.text?.toString() == "geometry-long-clicked" })
            status.forEach { it.recycle() }; root.recycle()
        } finally {
            automation.setOnAccessibilityEventListener(null)
            coordinator.discard()
            runId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
            app.adbManager.disconnect()
            shell("wm size reset")
            shell("rm -f /data/local/tmp/solopi-geometry-replay-fixture")
        }
    }

    @Test fun recordedLongClickIncludesDisplayGeometry() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_keyboard_fixture", false).putExtra("record_geometry_fixture", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        withTimeout(10_000) {
            while (automation.rootInActiveWindow?.let { root ->
                    val ready = root.packageName?.toString() == "com.alipay.pi.test"
                    root.recycle(); ready
                } != true) delay(50)
        }
        assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
        automation.setOnAccessibilityEventListener { event ->
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED && event.packageName?.toString() == "com.alipay.pi.test") {
                coordinator.onAccessibilityEvent(event)
            }
        }
        try {
            delay(30)
            val root = requireNotNull(automation.rootInActiveWindow)
            val nodes = root.findAccessibilityNodeInfosByText("b")
            val target = requireNotNull(nodes.firstOrNull { it.text?.toString() == "b" && it.isLongClickable })
            assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
            nodes.forEach { it.recycle() }; root.recycle()
            withTimeout(5_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_long_click" }) delay(25) }
            val step = coordinator.state.value.steps.single { it.toolName == "phone_long_click" }
            val geometry = requireNotNull(step.recordedDisplay)
            assertTrue(requireNotNull(geometry.width) > 1 && requireNotNull(geometry.height) > 1)
            assertTrue(RecordedDisplayMapper.map(step, geometry).isSuccess)
            assertTrue(RecordedDisplayMapper.map(step, geometry.copy(rotation = (requireNotNull(geometry.rotation) + 1) % 4)).isFailure)
        } finally { automation.setOnAccessibilityEventListener(null); coordinator.discard() }
    }

    @Test fun realRapidClicksAreRecordedSeparately() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val fullReplay = args.getString("disposableRapidReplay") == "1"
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        if (fullReplay) {
            app.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            for (command in listOf(
                "settings put secure enabled_accessibility_services ''",
                "settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService"
            )) automation.executeShellCommand(command).use { fd -> java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() } }
            withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        }
        if (fullReplay) automation.executeShellCommand("touch /data/local/tmp/solopi-rapid-click-fixture").use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        }
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_keyboard_fixture", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun clickTarget() {
            withTimeout(10_000) {
                while (true) {
                    val root = automation.rootInActiveWindow
                    val nodes = root?.findAccessibilityNodeInfosByText("b").orEmpty()
                    val target = nodes.firstOrNull { it.text?.toString() == "b" && it.isClickable }
                    val success = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    nodes.forEach { it.recycle() }; root?.recycle()
                    if (success) return@withTimeout
                    delay(50)
                }
            }
        }
        withTimeout(10_000) {
            while (automation.rootInActiveWindow?.let { root ->
                    val ready = root.packageName?.toString() == "com.alipay.pi.test"
                    root.recycle(); ready
                } != true) delay(50)
        }
        assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
        val times = java.util.Collections.synchronizedList(mutableListOf<Long>())
        automation.setOnAccessibilityEventListener { event ->
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && event.packageName?.toString() == "com.alipay.pi.test") {
                times.add(event.eventTime)
                coordinator.onAccessibilityEvent(event)
            }
        }
        var savedId: String? = null
        var runId: String? = null
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        try {
            delay(30)
            clickTarget(); delay(80); clickTarget()
            withTimeout(5_000) { while (times.size < 2) delay(25) }
            assertTrue("click event interval should be below the old debounce threshold", times[1] - times[0] in 1..399)
            val clicks = coordinator.state.value.steps.filter { it.toolName == "phone_click_element" || it.toolName == "phone_click" }
            assertEquals(2, clicks.size)
            assertEquals(clicks[0].toolName, clicks[1].toolName)
            assertEquals(clicks[0].arguments, clicks[1].arguments)
            assertEquals(true, clicks[0].arguments["exact_text"])
            if (fullReplay) {
                automation.setOnAccessibilityEventListener(null)
                coordinator.stop()
                val repository = dependencies.tests()
                savedId = repository.saveCase("rapid click fixture", "", coordinator.state.value.steps, "com.alipay.pi.test")
                val saved = repository.getSteps(savedId)
                assertEquals(2, saved.count { it.toolName == "phone_click_element" || it.toolName == "phone_click" })
                app.adbManager.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
                assertTrue(app.adbManager.isLocalConnected)
                app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                withTimeout(10_000) {
                    while (automation.rootInActiveWindow?.let { root ->
                            val nodes = root.findAccessibilityNodeInfosByText("Result: ")
                            val ready = nodes.any { it.text?.toString() == "Result: " }
                            nodes.forEach { it.recycle() }; root.recycle(); ready
                        } != true) delay(50)
                }
                runId = dependencies.engine().runSingleCase(savedId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
                val report = repository.getReportsByRun(runId).single()
                assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
                val root = requireNotNull(automation.rootInActiveWindow)
                val result = root.findAccessibilityNodeInfosByText("Result: bb")
                assertTrue("replay must deliver both clicks", result.any { it.text?.toString() == "Result: bb" })
                result.forEach { it.recycle() }; root.recycle()
            }
        } finally {
            automation.setOnAccessibilityEventListener(null)
            coordinator.discard()
            runId?.let { dependencies.tests().deleteRun(it) }
            savedId?.let { dependencies.tests().deleteCase(it) }
            if (fullReplay) {
                app.adbManager.disconnect()
                automation.executeShellCommand("rm -f /data/local/tmp/solopi-rapid-click-fixture").use { fd ->
                    java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
                }
            }
        }
    }

    @Test fun cancelledLaunchCannotDiscardReplacementSession() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val launched = CountDownLatch(1)
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) { launched.countDown() }
        }
        val coordinator = DirectRecordingCoordinator(context, TestOperationGate(), app.adbManager)
        val first = async(Dispatchers.IO) { coordinator.startTarget("com.android.settings", null, null) }
        try {
            assertTrue("fixture launch was not reached", launched.await(5, TimeUnit.SECONDS))
            val oldId = coordinator.state.value.recordingId
            coordinator.stop()
            coordinator.discard()
            assertTrue(coordinator.start(targetPackage = "org.example.replacement"))
            val newId = coordinator.state.value.recordingId
            assertTrue(oldId != newId)
            assertEquals(RecordingStartResult.LAUNCH_UNCONFIRMED, withTimeout(5_000) { first.await() })
            assertTrue(coordinator.state.value.isRecording)
            assertEquals(newId, coordinator.state.value.recordingId)
            assertEquals("org.example.replacement", coordinator.state.value.targetPackage)
        } finally {
            first.cancel()
            coordinator.discard()
        }
    }

    @Test fun legacyScrollRecordsDirectionFromRealConsecutiveEvents() = runBlocking {
        assumeTrue(android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P)
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val oldFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        withTimeout(10_000) {
            while (automation.rootInActiveWindow?.let { root ->
                    val ready = root.packageName?.toString() == "com.alipay.pi.test"
                    root.recycle(); ready
                } != true) delay(50)
        }
        assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
        val observed = java.util.Collections.synchronizedList(mutableListOf<String>())
        automation.setOnAccessibilityEventListener { event ->
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && event.packageName?.toString() == "com.alipay.pi.test") {
                val node = event.source
                val bounds = Rect().also { node?.getBoundsInScreen(it) }
                observed.add("x=${event.scrollX} y=${event.scrollY} maxX=${event.maxScrollX} maxY=${event.maxScrollY} id=${node?.viewIdResourceName} window=${node?.windowId} bounds=$bounds")
                node?.recycle()
                coordinator.onAccessibilityEvent(event)
            }
        }
        try {
            delay(50)
            suspend fun scroll(action: Int) {
                val root = requireNotNull(automation.rootInActiveWindow)
                val nodes = root.findAccessibilityNodeInfosByViewId("android:id/list")
                assertTrue(nodes.single().performAction(action))
                nodes.forEach { it.recycle() }; root.recycle()
                delay(200)
            }
            scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            scroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            scroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            delay(500)
            assertTrue("observed=$observed state=${coordinator.state.value}", coordinator.state.value.steps.count { it.toolName == "phone_scroll" } >= 2)
            assertEquals(listOf("up", "down"), coordinator.state.value.steps.filter { it.toolName == "phone_scroll" }.map { it.arguments["direction"] })
            assertTrue(coordinator.state.value.unknownScrollCount >= 1)
        } finally {
            automation.setOnAccessibilityEventListener(null)
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
            coordinator.discard()
        }
    }

    @Test fun legacyScrollRecordsActualSwipeDirection() = runBlocking {
        assumeTrue(android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P)
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val oldFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("scroll_only", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        withTimeout(10_000) {
            while (automation.rootInActiveWindow?.let { root ->
                    val ready = root.packageName?.toString() == "com.alipay.pi.test"
                    root.recycle(); ready
                } != true) delay(50)
        }
        assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
        val eventTypes = java.util.Collections.synchronizedList(mutableListOf<String>())
        automation.setOnAccessibilityEventListener { event ->
            if (event.packageName?.toString() == "com.alipay.pi.test") {
                eventTypes.add("${event.eventType}:${event.scrollY}")
                coordinator.onAccessibilityEvent(event)
            }
        }
        try {
            delay(50)
            for (command in listOf("input swipe 540 1300 540 700 250", "input swipe 540 1300 540 700 250",
                "input swipe 540 700 540 1300 250")) {
                automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
                delay(100)
            }
            delay(500)
            val directions = coordinator.state.value.steps.filter { it.toolName == "phone_scroll" }.map { it.arguments["direction"] }
            assertTrue("events=$eventTypes state=${coordinator.state.value}", "up" in directions && "down" in directions)
        } finally {
            automation.setOnAccessibilityEventListener(null)
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
            coordinator.discard()
        }
    }

    @Test fun legacyListScrollUsesVisibleItemChanges() = runBlocking {
        assumeTrue(android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P)
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("list_scroll_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        withTimeout(10_000) {
            while (automation.rootInActiveWindow?.let { root ->
                    val ready = root.packageName?.toString() == "com.alipay.pi.test"
                    root.recycle(); ready
                } != true) delay(50)
        }
        assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
        val observed = java.util.Collections.synchronizedList(mutableListOf<String>())
        automation.setOnAccessibilityEventListener { event ->
            if (event.packageName?.toString() == "com.alipay.pi.test") {
                if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED)
                    observed.add("first=${event.fromIndex} last=${event.toIndex} count=${event.itemCount} x=${event.scrollX} y=${event.scrollY} maxX=${event.maxScrollX} maxY=${event.maxScrollY} class=${event.source?.let { node -> node.className.toString().also { node.recycle() } }}")
                coordinator.onAccessibilityEvent(event)
            }
        }
        try {
            delay(50)
            for (command in listOf("input swipe 540 1300 540 700 250", "input swipe 540 1300 540 700 250",
                "input swipe 540 700 540 1300 250")) {
                automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
                delay(100)
            }
            delay(500)
            val directions = coordinator.state.value.steps.filter { it.toolName == "phone_scroll" }.map { it.arguments["direction"] }
            assertTrue("events=$observed state=${coordinator.state.value}", "up" in directions && "down" in directions)
        } finally { automation.setOnAccessibilityEventListener(null); coordinator.discard() }
    }

    @Test fun recordedNestedScrollReplaysInItsContainer() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableNestedScrollReplay") == "1")
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        var caseId: String? = null
        var runId: String? = null
        var missingRunId: String? = null
        fun shell(command: String) = automation.executeShellCommand(command).use { descriptor ->
            java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
        }
        fun launch(nested: Boolean) = app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("nested_scroll", nested).putExtra("scroll_only", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun inner(): AccessibilityNodeInfo = withTimeout(10_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val nodes = root?.findAccessibilityNodeInfosByText("nested-inner").orEmpty()
                val found = nodes.firstOrNull { it.contentDescription?.toString() == "nested-inner" && it.isVisibleToUser }
                nodes.filter { it !== found }.forEach { it.recycle() }; root?.recycle()
                if (found != null) return@withTimeout found
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
        try {
            app.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            shell("settings put secure accessibility_enabled 1")
            withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            launch(true)
            val initial = inner()
            val bounds = Rect().also(initial::getBoundsInScreen); initial.recycle()
            assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
            automation.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && event.packageName?.toString() == "com.alipay.pi.test") coordinator.onAccessibilityEvent(event)
            }
            delay(50)
            val target = inner()
            assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)); target.recycle()
            withTimeout(5_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_scroll" }) delay(50) }
            automation.setOnAccessibilityEventListener(null); coordinator.stop()
            val step = coordinator.state.value.steps.first { it.toolName == "phone_scroll" }
            assertEquals(true, step.arguments["node_scope"])
            assertEquals("nested-inner", step.arguments["desc"])
            caseId = dependencies.tests().saveCase("nested scroll fixture", "", listOf(step), "com.alipay.pi.test")
            launch(true); inner().recycle()
            runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
            val report = dependencies.tests().getReportsByRun(runId).single()
            assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            val root = requireNotNull(automation.rootInActiveWindow)
            val nodes = root.findAccessibilityNodeInfosByText("Nested item 0")
            assertFalse("inner list must move", nodes.any { it.text?.toString() == "Nested item 0" && it.isVisibleToUser })
            val innerNodes = root.findAccessibilityNodeInfosByText("nested-inner")
            val replayBounds = Rect().also { innerNodes.single().getBoundsInScreen(it) }
            assertEquals("outer container must remain in place", bounds, replayBounds)
            innerNodes.forEach { it.recycle() }
            nodes.forEach { it.recycle() }; root.recycle()
            launch(false)
            withTimeout(11_000) {
                while (true) {
                    val window = automation.rootInActiveWindow
                    val items = window?.findAccessibilityNodeInfosByText("Scroll item 0").orEmpty()
                    val ready = items.any { it.text?.toString() == "Scroll item 0" && it.isVisibleToUser }
                    items.forEach { it.recycle() }; window?.recycle()
                    if (ready) break
                    delay(50)
                }
            }
            val missing = com.alipay.pi.skill.builtin.PhoneAutomationSkill(app).execute(
                com.alipay.pi.skill.ToolCall("missing", "phone_scroll", com.google.gson.Gson().toJsonTree(step.arguments).asJsonObject))
            assertTrue(missing.isError)
            missingRunId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
            val missingReport = dependencies.tests().getReportsByRun(missingRunId).single()
            assertEquals(missingReport.errorMsg, TestStatus.ABORTED, missingReport.status)
            assertTrue(missingReport.errorMsg.orEmpty().contains("Scroll target node not found or ambiguous"))
            val after = requireNotNull(automation.rootInActiveWindow)
            val unchanged = after.findAccessibilityNodeInfosByText("Scroll item 0")
            assertTrue(unchanged.any { it.text?.toString() == "Scroll item 0" && it.isVisibleToUser })
            unchanged.forEach { it.recycle() }; after.recycle()
            app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.DuplicateScrollFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(12_000) {
                while (true) {
                    val window = AccessibilityCoreService.instance?.rootInActiveWindow
                    val items = window?.findAccessibilityNodeInfosByText("duplicate-scroll").orEmpty()
                    val ready = items.count { it.contentDescription?.toString() == "duplicate-scroll" && it.isVisibleToUser } == 2
                    items.forEach { it.recycle() }; window?.recycle()
                    if (ready) break
                    delay(50)
                }
            }
            val ambiguousArgs = com.google.gson.Gson().toJsonTree(step.arguments).asJsonObject.apply { addProperty("desc", "duplicate-scroll") }
            val ambiguous = com.alipay.pi.skill.builtin.PhoneAutomationSkill(app).execute(
                com.alipay.pi.skill.ToolCall("ambiguous", "phone_scroll", ambiguousArgs))
            assertTrue(ambiguous.isError)
            assertTrue(ambiguous.content.contains("ambiguous"))
            val duplicateRoot = requireNotNull(automation.rootInActiveWindow)
            for (group in 0..1) {
                val items = duplicateRoot.findAccessibilityNodeInfosByText("Duplicate $group item 0")
                assertTrue(items.any { it.text?.toString() == "Duplicate $group item 0" && it.isVisibleToUser })
                items.forEach { it.recycle() }
            }
            duplicateRoot.recycle()
            shell("settings delete secure enabled_accessibility_services")
            withTimeout(10_000) { while (AccessibilityCoreService.isRunning()) delay(100) }
            val unavailable = com.alipay.pi.skill.builtin.PhoneAutomationSkill(app).execute(
                com.alipay.pi.skill.ToolCall("unavailable", "phone_scroll", ambiguousArgs))
            assertTrue(unavailable.isError && unavailable.content.contains("requires accessibility"))
            val unchangedRoot = requireNotNull(automation.rootInActiveWindow)
            for (group in 0..1) {
                val items = unchangedRoot.findAccessibilityNodeInfosByText("Duplicate $group item 0")
                assertTrue(items.any { it.text?.toString() == "Duplicate $group item 0" && it.isVisibleToUser })
                items.forEach { it.recycle() }
            }
            unchangedRoot.recycle()
        } finally {
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            automation.setOnAccessibilityEventListener(null); coordinator.discard()
            runId?.let { dependencies.tests().deleteRun(it) }
            missingRunId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
        }
    }

    @Test fun legacyListRecordedScrollReplaysThroughEngine() = runBlocking {
        assumeTrue(android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P)
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableScrollReplay") == "1")
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        var caseId: String? = null
        var runId: String? = null
        fun shell(command: String) = automation.executeShellCommand(command).use { descriptor ->
            java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
        }
        fun launch() = app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("list_scroll_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun waitForFirstItem() = withTimeout(10_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val nodes = root?.findAccessibilityNodeInfosByText("Virtual item 0").orEmpty()
                val visible = nodes.any { it.text?.toString() == "Virtual item 0" && it.isVisibleToUser }
                nodes.forEach { it.recycle() }; root?.recycle()
                if (visible) break
                delay(50)
            }
        }
        try {
            app.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            shell("settings put secure accessibility_enabled 1")
            withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            launch(); waitForFirstItem()
            assertTrue(coordinator.start(targetPackage = "com.alipay.pi.test"))
            automation.setOnAccessibilityEventListener { event ->
                if (event.packageName?.toString() == "com.alipay.pi.test") coordinator.onAccessibilityEvent(event)
            }
            delay(50)
            repeat(2) { shell("input swipe 540 1300 540 700 250"); delay(100) }
            withTimeout(5_000) {
                while (coordinator.state.value.steps.none { it.toolName == "phone_scroll" && it.arguments["direction"] == "up" }) delay(50)
            }
            automation.setOnAccessibilityEventListener(null)
            coordinator.stop()
            val scroll = coordinator.state.value.steps.first { it.toolName == "phone_scroll" && it.arguments["direction"] == "up" }
            caseId = dependencies.tests().saveCase("legacy list scroll fixture", "", listOf(scroll), "com.alipay.pi.test")
            launch(); waitForFirstItem()
            withTimeout(10_000) {
                while (true) {
                    val root = AccessibilityCoreService.instance?.rootInActiveWindow
                    val matches = root?.findAccessibilityNodeInfosByText("virtual-list").orEmpty()
                    val found = matches.any { it.contentDescription?.toString() == "virtual-list" && it.isVisibleToUser }
                    matches.forEach { it.recycle() }; root?.recycle()
                    if (found) break
                    delay(100)
                }
            }
            runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
            val report = dependencies.tests().getReportsByRun(runId).single()
            assertEquals("${report.errorMsg}; scroll=${scroll.arguments}", TestStatus.PASSED, report.status)
            val root = requireNotNull(automation.rootInActiveWindow)
            val first = root.findAccessibilityNodeInfosByText("Virtual item 0")
            assertFalse("replay must move the list", first.any { it.text?.toString() == "Virtual item 0" && it.isVisibleToUser })
            first.forEach { it.recycle() }; root.recycle()
        } finally {
            automation.setOnAccessibilityEventListener(null)
            coordinator.discard()
            runId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
        }
    }

    @Test fun scrollWithoutDirectionIsReportedAndNotRecorded() {
        assumeTrue(android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P)
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        assertTrue(coordinator.start(targetPackage = "org.example.fixture"))
        try {
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_SCROLLED).apply {
                packageName = "org.example.fixture"
                eventTime = SystemClock.uptimeMillis() + 1
            }
            android.view.accessibility.AccessibilityRecord::class.java.getDeclaredMethod("setSealed", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(event, true)
            try { coordinator.onAccessibilityEvent(event) } finally { event.recycle() }
            assertEquals(1, coordinator.state.value.unknownScrollCount)
            assertTrue(coordinator.state.value.steps.none { it.toolName == "phone_scroll" })
        } finally { coordinator.discard() }
    }

    @Test fun queuedOldEventCannotEnterNewRecording() {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        fun window(time: Long) = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = "org.example.fixture"
            eventTime = time
        }
        assertTrue(coordinator.start(targetPackage = "org.example.fixture"))
        val oldTime = SystemClock.uptimeMillis()
        coordinator.stop()
        coordinator.discard()
        SystemClock.sleep(3)
        assertTrue(coordinator.start(targetPackage = "org.example.fixture"))
        try {
            coordinator.onAccessibilityEvent(window(oldTime))
            coordinator.onAccessibilityEvent(window(0))
            assertFalse(coordinator.state.value.targetWindowObserved)
            assertTrue(coordinator.state.value.steps.isEmpty())
            SystemClock.sleep(3)
            coordinator.onAccessibilityEvent(window(SystemClock.uptimeMillis()))
            assertTrue(coordinator.state.value.targetWindowObserved)
            assertTrue(coordinator.state.value.steps.any { it.toolName == "phone_open_app" })
        } finally {
            coordinator.discard()
        }
    }
}
