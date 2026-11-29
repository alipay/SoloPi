package com.alipay.pi.service.accessibility

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.app.AlertDialog
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.testing.RecordingManualActionGate
import com.alipay.pi.testing.RecordingStartResult
import com.alipay.pi.testing.RecordingNodeSelectionPolicy
import com.alipay.pi.testing.ReplayOptions
import com.alipay.pi.data.model.TestStatus
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingOverlayLifecycleInstrumentedTest {
    @Test fun nodeGestureRejectsTargetChangedBeforeDispatch() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableNodeGestureChanged") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("node_draw_fixture", true).putExtra("node_draw_hide_on_click", true)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        withTimeout(10_000) {
            while (RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")?.nodes?.none { it.description == "node-draw-target" } != false) delay(50)
        }
        var changed = false
        val result = kotlinx.coroutines.withContext(com.alipay.pi.testing.RecordingManualTargetContext {
            val root = service.rootInActiveWindow
            val nodes = root?.findAccessibilityNodeInfosByText("node-draw-target").orEmpty()
            try { changed = nodes.singleOrNull()?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true }
            finally { nodes.forEach { it.recycle() }; root?.recycle() }
            true
        }) {
            deps.registry().executeTool(com.alipay.pi.skill.ToolCall("changed-gesture", "phone_gesture", com.google.gson.JsonObject().apply {
                addProperty("desc", "node-draw-target"); addProperty("legacy_node", true); addProperty("require_non_sensitive", true)
                add("legacy_node_points", com.google.gson.JsonParser.parseString("[{\"x\":0.2,\"y\":0.2},{\"x\":0.8,\"y\":0.8}]"))
                addProperty("duration_ms", 600)
            }))
        }
        assertTrue("Fixture must change after the initial lookup", changed)
        assertTrue("A changed node must reject the gesture", result.isError ||
            !com.google.gson.JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
    }

    @Test fun nodeGestureRejectsSensitiveTarget() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableNodeGestureSensitive") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("legacy_unicode_input_fixture", true).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        withTimeout(10_000) {
            while (true) {
                val root = service.rootInActiveWindow
                val found = root?.findAccessibilityNodeInfosByText("legacy-unicode-field").orEmpty()
                val ready = found.any { it.isPassword }
                found.forEach { it.recycle() }; root?.recycle()
                if (ready) break
                delay(50)
            }
        }
        val result = deps.registry().executeTool(com.alipay.pi.skill.ToolCall("sensitive-gesture", "phone_gesture", com.google.gson.JsonObject().apply {
            addProperty("desc", "legacy-unicode-field"); addProperty("legacy_node", true); addProperty("require_non_sensitive", true)
            add("legacy_node_points", com.google.gson.JsonParser.parseString("[{\"x\":0.2,\"y\":0.2},{\"x\":0.8,\"y\":0.8}]"))
            addProperty("duration_ms", 600)
        }))
        assertTrue("Sensitive nodes must not receive recorded gestures", result.isError ||
            !com.google.gson.JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
    }

    @Test fun globalDrawnGestureRecordsAndReplays() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableDrawGesture") == "1")
        val nodeGesture = InstrumentationRegistry.getArguments().getString("disposableNodeDrawGesture") == "1"
        val rotateDuringDraw = InstrumentationRegistry.getArguments().getString("disposableRotateDrawGesture") == "1"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        val settings = service.soloPiSettingsRepository
        val previous = settings.settingsFlow.first().automationFloatingControls
        var caseId: String? = null
        var runId: String? = null
        suspend fun snapshot(): RecordingNodeTreeSnapshot.Snapshot = withTimeout(10_000) {
            var result: RecordingNodeTreeSnapshot.Snapshot? = null
            val expected = if (nodeGesture) "node-draw-target" else "scroll-fixture"
            while (result?.nodes?.none { it.description == expected } != false) {
                result = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")
                if (result?.nodes?.none { it.description == expected } != false) delay(50)
            }
            requireNotNull(result)
        }
        fun positions(s: RecordingNodeTreeSnapshot.Snapshot) = s.nodes.filter { it.visible && !it.text.isNullOrBlank() }.map { it.text to it.bounds }.toSet()
        fun openFixture() = app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("node_draw_fixture", nodeGesture)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.startTarget("com.alipay.pi.test", "draw gesture", null) == RecordingStartResult.STARTED)
            openFixture()
            val initial = snapshot()
            val before = positions(initial)
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val buttonField = RecordingActionOverlay::class.java.getDeclaredField("globalButton").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val overlay = withTimeout(5_000) { while (overlayField.get(service)?.let { buttonField.get(it) } == null) delay(50); requireNotNull(overlayField.get(service)) }
            if (nodeGesture) {
                val blockerField = RecordingActionOverlay::class.java.getDeclaredField("touchBlocker").apply { isAccessible = true }
                val blocker = withTimeout(5_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50); blockerField.get(overlay) as View }
                val bounds = initial.nodes.single { it.description == "node-draw-target" }.bounds
                instrumentation.runOnMainSync {
                    val now = SystemClock.uptimeMillis(); val x = (bounds.left + bounds.right) / 2f; val y = (bounds.top + bounds.bottom) / 2f
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(now, now + 1, action, x, y, 0); blocker.dispatchTouchEvent(event); event.recycle()
                    }
                }
            } else instrumentation.runOnMainSync { (buttonField.get(overlay) as Button).performClick() }
            val menu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val groups = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                groups.performItemClick(groups.getChildAt(2), 2, groups.adapter.getItemId(2))
                val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                val index = if (nodeGesture) 4 else 7
                items.performItemClick(null, index, items.adapter.getItemId(index))
            }
            val dialog = withTimeout(15_000) { while (dialogField.get(overlay) == null || dialogField.get(overlay) === menu) delay(50); dialogField.get(overlay) as AlertDialog }
            val pad = requireNotNull(dialog.window!!.decorView.findViewWithTag<View>("recording_gesture_pad"))
            withTimeout(5_000) { while (pad.height == 0 || pad.width == 0) delay(50) }
            instrumentation.runOnMainSync {
                val now = SystemClock.uptimeMillis()
                val x = pad.width / 2f
                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, pad.height * 0.7f, 0)
                val cancel = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_CANCEL, x, pad.height * 0.7f, 0)
                pad.dispatchTouchEvent(down); pad.dispatchTouchEvent(cancel); down.recycle(); cancel.recycle()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                assertTrue("Cancelled path must not be accepted", dialog.isShowing)
                for ((action, y) in listOf(MotionEvent.ACTION_DOWN to pad.height * 0.7f, MotionEvent.ACTION_MOVE to pad.height * 0.5f, MotionEvent.ACTION_UP to pad.height * 0.3f)) {
                    val event = MotionEvent.obtain(now, now + 100, action, x, y, 0)
                    pad.dispatchTouchEvent(event); event.recycle()
                }
                if (!rotateDuringDraw) dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            if (rotateDuringDraw) {
                val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                fun shell(command: String) = automation.executeShellCommand(command).use { descriptor ->
                    java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
                }
                try {
                    shell("settings put system accelerometer_rotation 0")
                    shell("settings put system user_rotation 1")
                    val display = app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)
                    withTimeout(10_000) { while (display.rotation != android.view.Surface.ROTATION_90) delay(50) }
                    assertTrue("Accessibility service must remain connected", AccessibilityCoreService.instance === service)
                    assertTrue("Drawing dialog must remain available after rotation", dialog.isShowing)
                    assertNotNull("Drawn path must still be available for confirmation", (pad as RecordingGesturePad).gesture())
                    instrumentation.runOnMainSync { dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
                    delay(1500)
                    assertTrue("Rotated screenshot coordinates must not be recorded", coordinator.state.value.steps.none { it.toolName == "phone_gesture" })
                    assertTrue("Rejected dispatch must leave an error state", coordinator.state.value.recordingError)
                    return@runBlocking
                } finally {
                    shell("settings put system user_rotation 0")
                    shell("settings put system accelerometer_rotation 1")
                }
            }
            withTimeout(15_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_gesture" } && coordinator.state.value.isRecording) delay(50) }
            val gesture = coordinator.state.value.steps.single { it.toolName == "phone_gesture" }
            if (nodeGesture) assertTrue(gesture.arguments["legacy_node_points"] != null && gesture.arguments["require_non_sensitive"] == true)
            assertTrue(before != positions(snapshot()))
            coordinator.stopAndAwait()
            openFixture()
            withTimeout(10_000) { while (positions(snapshot()) != before) delay(50) }
            caseId = deps.tests().saveCase("draw gesture fixture", "", listOf(gesture), targetPackage = "com.alipay.pi.test")
            runId = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            withTimeout(5_000) { while (positions(snapshot()) == before) delay(50) }
        } finally {
            coordinator.discard()
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = previous) }
        }
    }

    @Test fun floatingToastAssertionRecordsAndReplays() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableToastAssertion") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val numeric = InstrumentationRegistry.getArguments().getString("disposableNumericToast") == "1"
        val checkExpression = InstrumentationRegistry.getArguments().getString("disposableExpressionCheck") == "1"
        val scheme = InstrumentationRegistry.getArguments().getString("disposableSchemeRecord") == "1"
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        var caseId: String? = null
        var runId: String? = null
        var negativeCase: String? = null
        var negativeRun: String? = null
        fun openFixture() = app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("toast_assert_fixture", true).putExtra("toast_numeric_fixture", numeric)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun awaitFixture() = withTimeout(10_000) {
            while (RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")?.nodes?.none { it.description == "toast-trigger" } != false) delay(50)
        }
        fun findEdit(view: View): EditText? {
            if (view is EditText) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) findEdit(view.getChildAt(index))?.let { return it }
            return null
        }
        fun findSpinner(view: View): android.widget.Spinner? {
            if (view is android.widget.Spinner) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) findSpinner(view.getChildAt(index))?.let { return it }
            return null
        }
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.startTarget("com.alipay.pi.test", "toast fixture", null) == RecordingStartResult.STARTED)
            openFixture()
            awaitFixture()
            if (scheme) {
                val rejected = kotlinx.coroutines.withContext(com.alipay.pi.testing.RecordingManualTargetContext { false }) {
                    deps.registry().executeTool(com.alipay.pi.skill.ToolCall("scheme-rejected", "phone_open_scheme", com.google.gson.JsonObject().apply {
                        addProperty("uri", "solopitest://fixture/next")
                    }))
                }
                assertTrue(rejected.content, rejected.isError || !com.google.gson.JsonParser.parseString(rejected.content).asJsonObject.get("success").asBoolean)
                awaitFixture()
            }
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val buttonField = RecordingActionOverlay::class.java.getDeclaredField("globalButton").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val overlay = withTimeout(5_000) { while (overlayField.get(service)?.let { buttonField.get(it) } == null) delay(50); requireNotNull(overlayField.get(service)) }
            instrumentation.runOnMainSync { (buttonField.get(overlay) as Button).performClick() }
            val menu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val groups = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                val groupIndex = if (checkExpression) 3 else 1
                groups.performItemClick(groups.getChildAt(groupIndex), groupIndex, groups.adapter.getItemId(groupIndex))
                val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                val itemIndex = if (checkExpression || scheme) 1 else 0
                items.performItemClick(items.getChildAt(itemIndex), itemIndex, items.adapter.getItemId(itemIndex))
            }
            val dialog = withTimeout(5_000) { while (dialogField.get(overlay) == null || dialogField.get(overlay) === menu) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val edit = requireNotNull(findEdit(dialog.window!!.decorView))
                if (checkExpression || scheme) {
                    edit.setText("invalid")
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    assertTrue(dialog.isShowing && edit.error != null)
                } else if (numeric) {
                    requireNotNull(findSpinner(dialog.window!!.decorView)).setSelection(3)
                    edit.setText("not a number")
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    assertTrue(dialog.isShowing && edit.error != null)
                }
                edit.setText(if (scheme) "solopitest://fixture/next" else if (checkExpression) "${'$'}{count} >= 1" else if (numeric) "40" else "fixture toast")
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            if (scheme) {
                withTimeout(10_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_open_scheme" } && coordinator.state.value.isRecording) delay(50) }
                val step = coordinator.state.value.steps.single { it.toolName == "phone_open_scheme" }
                suspend fun awaitNext() = withTimeout(10_000) {
                    while (RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")?.nodes?.none { it.text == "Next page taps: 0" } != false) delay(50)
                }
                awaitNext()
                val blockerField = RecordingActionOverlay::class.java.getDeclaredField("touchBlocker").apply { isAccessible = true }
                val blocker = withTimeout(5_000) {
                    while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50)
                    blockerField.get(overlay) as View
                }
                val next = requireNotNull(RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test"))
                    .nodes.single { it.text == "Next page taps: 0" }.bounds
                instrumentation.runOnMainSync {
                    val now = SystemClock.uptimeMillis(); val x = next.left + (next.right - next.left) / 4f; val y = next.top + (next.bottom - next.top) / 4f
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(now, now + 1, action, x, y, 0); blocker.dispatchTouchEvent(event); event.recycle()
                    }
                }
                val nodeMenu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
                instrumentation.runOnMainSync {
                    val items = nodeMenu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                    items.performItemClick(items.getChildAt(0), 0, items.adapter.getItemId(0))
                }
                withTimeout(10_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_click_element_at" } && coordinator.state.value.isRecording) delay(50) }
                val recorded = coordinator.state.value.steps
                val schemeIndex = recorded.indexOfFirst { it.id == step.id }
                assertTrue("A following action must not reopen the app", recorded.drop(schemeIndex + 1).none { it.toolName == "phone_open_app" })
                val click = recorded.single { it.toolName == "phone_click_element_at" }
                assertTrue("The recorded click must preserve the chosen point", (click.arguments["fraction_x"] as? Number)?.toDouble()?.let { it in 0.20..0.30 } == true)
                assertTrue("The recorded click must preserve the chosen point", (click.arguments["fraction_y"] as? Number)?.toDouble()?.let { it in 0.20..0.30 } == true)
                if (InstrumentationRegistry.getArguments().getString("disposableRepeatOverlayTouch") == "1") {
                    withTimeout(10_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50) }
                    val after = withTimeout(10_000) {
                        var node: com.alipay.pi.testing.RecordingNodeSelectionPolicy.Node? = null
                        while (node == null) {
                            node = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")?.nodes?.firstOrNull { it.text == "Next page taps: 1" }
                            if (node == null) delay(50)
                        }
                        node
                    }
                    val bounds = after.bounds
                    instrumentation.sendStatus(1, android.os.Bundle().apply { putString("repeatOverlayTouch", "${(bounds.left + bounds.right) / 2},${(bounds.top + bounds.bottom) / 2}") })
                    val secondMenu = withTimeout(20_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
                    instrumentation.runOnMainSync { secondMenu.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
                    withTimeout(5_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50) }
                    assertTrue(coordinator.state.value.isRecording && !coordinator.state.value.isPaused)
                    assertTrue(coordinator.state.value.steps.count { it.toolName == "phone_click_element_at" } == 1)
                }
                coordinator.stopAndAwait()
                openFixture(); awaitFixture()
                caseId = deps.tests().saveCase("scheme fixture", "", listOf(step, click), targetPackage = "com.alipay.pi.test")
                runId = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
                org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
                withTimeout(10_000) { while (RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")?.nodes?.none { it.text == "Next page taps: 1" } != false) delay(50) }
                return@runBlocking
            }
            if (checkExpression) {
                withTimeout(10_000) { while (coordinator.state.value.steps.none { it.toolName == "solopi_check" } && coordinator.state.value.isRecording) delay(50) }
                val check = coordinator.state.value.steps.single { it.toolName == "solopi_check" }
                coordinator.stopAndAwait()
                openFixture(); awaitFixture()
                val variable = com.alipay.pi.data.model.TestStep(toolName = "solopi_set_variable", arguments = mapOf("name" to "count", "value" to "1", "type" to "integer"))
                caseId = deps.tests().saveCase("check fixture", "", listOf(variable, check), targetPackage = "com.alipay.pi.test")
                runId = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
                org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
                negativeCase = deps.tests().saveCase("check failure fixture", "", listOf(variable.copy(arguments = variable.arguments + ("value" to "0")), check), targetPackage = "com.alipay.pi.test")
                negativeRun = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(negativeCase), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                val failedReport = deps.tests().getReportsByRun(requireNotNull(negativeRun)).single()
                org.junit.Assert.assertEquals(TestStatus.ABORTED, failedReport.status)
                assertTrue(failedReport.errorMsg.orEmpty(), failedReport.errorMsg.orEmpty().contains("Check failed"))
                return@runBlocking
            }
            withTimeout(10_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_assert_toast" } && coordinator.state.value.isRecording) delay(50) }
            val assertion = coordinator.state.value.steps.single { it.toolName == "phone_assert_toast" }
            assertTrue(assertion.arguments["package_name"] == "com.alipay.pi.test")
            assertTrue(assertion.arguments["mode"] == if (numeric) "greater_than" else "contains")
            coordinator.stopAndAwait()
            openFixture(); awaitFixture()
            val click = com.alipay.pi.data.model.TestStep(toolName = "phone_click_element_at", arguments = mapOf("desc" to "toast-trigger"))
            caseId = deps.tests().saveCase("toast fixture", "", listOf(click, assertion), targetPackage = "com.alipay.pi.test")
            runId = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
        } finally {
            coordinator.discard()
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            negativeRun?.let { deps.tests().deleteRun(it) }
            negativeCase?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun inputRequiringFocusRejectsUnfocusedAndAcceptsFocusedTarget() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableFocusInput") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("legacy_unicode_input_fixture", false).putExtra("keep_input_unfocused", true)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun snapshot() = withTimeout(10_000) {
            var value: RecordingNodeTreeSnapshot.Snapshot? = null
            while (value?.nodes?.none { it.description == "legacy-unicode-field" } != false) {
                value = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")
                if (value?.nodes?.none { it.description == "legacy-unicode-field" } != false) delay(50)
            }
            requireNotNull(value)
        }
        suspend fun write() = deps.registry().executeTool(com.alipay.pi.skill.ToolCall("focus-input", "phone_legacy_input_node", com.google.gson.JsonObject().apply {
            addProperty("desc", "legacy-unicode-field"); addProperty("input_text", "changed"); addProperty("require_input_focus", true)
        }))
        snapshot()
        val rejected = write()
        assertTrue(rejected.content, rejected.isError || !com.google.gson.JsonParser.parseString(rejected.content).asJsonObject.get("success").asBoolean)
        assertTrue(snapshot().nodes.any { it.description == "legacy-unicode-field" && it.text == "before" })
        instrumentationFocus(service, "legacy-unicode-field")
        val accepted = write()
        assertTrue(accepted.content, !accepted.isError && com.google.gson.JsonParser.parseString(accepted.content).asJsonObject.get("success").asBoolean)
        assertTrue(snapshot().nodes.any { it.description == "legacy-unicode-field" && it.text == "changed" })
    }

    private fun instrumentationFocus(service: AccessibilityCoreService, description: String) {
        val root = requireNotNull(service.rootInActiveWindow)
        fun find(node: android.view.accessibility.AccessibilityNodeInfo): android.view.accessibility.AccessibilityNodeInfo? {
            if (node.contentDescription?.toString() == description) return android.view.accessibility.AccessibilityNodeInfo.obtain(node)
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { find(child)?.let { return it } } finally { child.recycle() }
            }
            return null
        }
        val node = find(root)
        try { assertTrue(requireNotNull(node).isFocused || node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS)) }
        finally { node?.recycle(); root.recycle() }
    }

    @Test fun floatingInputSearchRecordsBothStepsAndReplays() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableInputSearch") == "1")
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull())
        val clickInput = InstrumentationRegistry.getArguments().getString("disposableClickInput") == "1"
        val globalInput = InstrumentationRegistry.getArguments().getString("disposableGlobalInput") == "1"
        val globalNoFocus = InstrumentationRegistry.getArguments().getString("disposableGlobalNoFocus") == "1"
        val noFocus = InstrumentationRegistry.getArguments().getString("disposableClickInputNoFocus") == "1"
        val rejectSearch = InstrumentationRegistry.getArguments().getString("disposableRejectSearch") == "1"
        val noAdb = InstrumentationRegistry.getArguments().getString("disposableSearchNoAdb") == "1"
        val targetDescription = if (rejectSearch) "legacy-unicode-field-reject" else "legacy-unicode-field"
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val recording = deps.recording()
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        var caseId: String? = null
        var runId: String? = null
        suspend fun snapshot(): RecordingNodeTreeSnapshot.Snapshot = withTimeout(10_000) {
            var value: RecordingNodeTreeSnapshot.Snapshot? = null
            while (value == null || value.nodes.none { it.description == targetDescription }) {
                value = AccessibilityCoreService.instance?.let { RecordingNodeTreeSnapshot.captureActive(it, "com.alipay.pi.test") }
                if (value == null || value.nodes.none { it.description == targetDescription }) delay(100)
            }
            value
        }
        fun openFixture() = app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("legacy_unicode_input_fixture", false).putExtra("legacy_editor_action", android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
            .putExtra("legacy_reject_editor_action", rejectSearch)
            .putExtra("click_without_focus_fixture", noFocus).putExtra("keep_input_unfocused", noFocus || globalNoFocus)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun awaitSubmitted() = withTimeout(10_000) {
            while (snapshot().nodes.none { it.text == "editor-action:${android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH}" }) delay(100)
        }
        fun findEdit(view: View): EditText? {
            if (view is EditText) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) findEdit(view.getChildAt(index))?.let { return it }
            return null
        }
        try {
            if (noAdb || clickInput || globalInput) app.adbManager.disconnect()
            else withTimeout(20_000) { while (!app.adbManager.isLocalConnected) { app.adbManager.connect("127.0.0.1", port); if (!app.adbManager.isLocalConnected) delay(250) } }
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(recording.startTarget("com.alipay.pi.test", "search fixture", null) == RecordingStartResult.STARTED)
            openFixture()
            val initial = snapshot()
            val field = initial.nodes.single { it.description == if (noFocus) "click-without-focus" else targetDescription }
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val blockerField = RecordingActionOverlay::class.java.getDeclaredField("touchBlocker").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val overlay = withTimeout(5_000) { while (overlayField.get(service)?.let { blockerField.get(it) } == null) delay(50); requireNotNull(overlayField.get(service)) }
            val blocker = withTimeout(5_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50); blockerField.get(overlay) as View }
            if (globalInput) {
                if (!globalNoFocus) instrumentationFocus(service, targetDescription)
                val button = RecordingActionOverlay::class.java.getDeclaredField("globalButton").apply { isAccessible = true }.get(overlay) as Button
                instrumentation.runOnMainSync { button.performClick() }
            } else instrumentation.runOnMainSync {
                val x = (field.bounds.left + field.bounds.right) / 2f
                val y = (field.bounds.top + field.bounds.bottom) / 2f
                val now = SystemClock.uptimeMillis()
                MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0).also { blocker.dispatchTouchEvent(it); it.recycle() }
                MotionEvent.obtain(now, now + 1, MotionEvent.ACTION_UP, x, y, 0).also { blocker.dispatchTouchEvent(it); it.recycle() }
            }
            val menu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val groups = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                val groupIndex = if (globalInput) 2 else if (clickInput) 0 else 1
                groups.performItemClick(groups.getChildAt(groupIndex), groupIndex, groups.adapter.getItemId(groupIndex))
                val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                val itemIndex = if (globalInput) 6 else if (clickInput) 4 else 1
                items.performItemClick(items.getChildAt(itemIndex), itemIndex, items.adapter.getItemId(itemIndex))
            }
            if (globalInput && globalNoFocus) {
                withTimeout(5_000) { while (dialogField.get(overlay) != null) delay(50) }
                assertTrue(recording.state.value.steps.none { it.toolName == "phone_legacy_input_node" })
                assertTrue(snapshot().nodes.any { it.description == targetDescription && it.text == "before" })
                return@runBlocking
            }
            val input = withTimeout(5_000) { while (dialogField.get(overlay) == null || dialogField.get(overlay) === menu) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync { requireNotNull(findEdit(input.window!!.decorView)).setText("query"); input.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
            if (globalInput) {
                withTimeout(30_000) { while (recording.state.value.steps.none { it.toolName == "phone_legacy_input_node" } && recording.state.value.isRecording) delay(100) }
                val step = recording.state.value.steps.single { it.toolName == "phone_legacy_input_node" }
                assertTrue(step.arguments["require_input_focus"] == true)
                assertTrue(snapshot().nodes.any { it.description == targetDescription && it.text == "query" })
                recording.stopAndAwait()
                openFixture(); snapshot(); instrumentationFocus(service, targetDescription)
                caseId = deps.tests().saveCase("global input fixture", "", listOf(step), targetPackage = "com.alipay.pi.test")
                runId = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
                org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
                assertTrue(snapshot().nodes.any { it.description == targetDescription && it.text == "query" })
                return@runBlocking
            }
            if (clickInput) {
                if (noFocus) {
                    withTimeout(15_000) { while (recording.state.value.steps.none { it.toolName == "phone_click_element_at" } && recording.state.value.isRecording) delay(50) }
                    withTimeout(10_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE && recording.state.value.isRecording) delay(50) }
                    assertTrue(recording.state.value.steps.count { it.toolName == "phone_click_element_at" } == 1)
                    assertTrue(recording.state.value.steps.none { it.toolName == "phone_legacy_input_node" })
                    assertTrue(snapshot().nodes.any { it.description == targetDescription && it.text == "before" })
                    return@runBlocking
                }
                withTimeout(30_000) { while (recording.state.value.steps.none { it.toolName == "phone_legacy_input_node" } && recording.state.value.isRecording) delay(100) }
                val steps = recording.state.value.steps.filter { it.toolName in setOf("phone_click_element_at", "phone_legacy_input_node") }
                assertTrue("Click and input must be recorded in order: ${steps.map { it.toolName }}", steps.map { it.toolName } == listOf("phone_click_element_at", "phone_legacy_input_node"))
                assertTrue(steps.last().arguments["require_input_focus"] == true)
                assertTrue(snapshot().nodes.any { it.description == targetDescription && it.text == "query" })
                recording.stopAndAwait()
                openFixture()
                snapshot()
                caseId = deps.tests().saveCase("click input fixture", "", steps, targetPackage = "com.alipay.pi.test")
                runId = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
                org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
                assertTrue(snapshot().nodes.any { it.description == targetDescription && it.text == "query" })
                return@runBlocking
            }
            if (noAdb) {
                assertTrue("Missing local ADB must leave the dialog open", input.isShowing)
                assertNotNull("Missing local ADB must show an explanation", requireNotNull(findEdit(input.window!!.decorView)).error)
                assertTrue("No input should be recorded", recording.state.value.steps.none { it.toolName == "phone_legacy_input_node" })
                return@runBlocking
            }
            withTimeout(30_000) { while (recording.state.value.steps.none { it.toolName == "phone_press_enter" } && recording.state.value.isRecording) delay(100) }
            val steps = recording.state.value.steps.filter { it.toolName in setOf("phone_legacy_input_node", "phone_press_enter") }
            if (rejectSearch) {
                assertTrue("Both dispatched actions must remain in the draft", steps.map { it.toolName } == listOf("phone_legacy_input_node", "phone_press_enter"))
                withTimeout(10_000) { while (snapshot().nodes.none { it.text == "editor-action:rejected" }) delay(100) }
                return@runBlocking
            }
            assertTrue("Search must record input and submit in order", steps.map { it.toolName } == listOf("phone_legacy_input_node", "phone_press_enter"))
            awaitSubmitted()
            recording.stopAndAwait()
            openFixture()
            snapshot()
            caseId = deps.tests().saveCase("search fixture", "", steps, targetPackage = "com.alipay.pi.test")
            runId = withTimeout(40_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            awaitSubmitted()
        } finally {
            recording.discard()
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            app.adbManager.disconnect()
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun stoppingFloatingRecordingReturnsToDraft() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayLifecycle") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val recording = deps.recording()
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(recording.startTarget("com.alipay.pi.test", "stop fixture", null) == RecordingStartResult.STARTED)
            assertTrue(recording.state.value.hasDraft)
            val id = recording.state.value.recordingId
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val controlsField = RecordingActionOverlay::class.java.getDeclaredField("controls").apply { isAccessible = true }
            val controls = withTimeout(5_000) {
                while (overlayField.get(service)?.let { controlsField.get(it) } == null) delay(50)
                controlsField.get(requireNotNull(overlayField.get(service))) as ViewGroup
            }
            val header = controls.getChildAt(0) as ViewGroup
            val overlay = requireNotNull(overlayField.get(service))
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val blockerField = RecordingActionOverlay::class.java.getDeclaredField("touchBlocker").apply { isAccessible = true }
            val icon = header.getChildAt(0)
            org.junit.Assert.assertEquals(0.5f, icon.alpha, 0f)
            val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            withTimeout(5_000) { while (icon.width == 0 || icon.height == 0) delay(50) }
            fun tapView(view: View) {
                val bounds = android.graphics.Rect()
                val point = IntArray(2)
                instrumentation.runOnMainSync {
                    assertTrue("Control must be visible", view.getGlobalVisibleRect(bounds) && bounds.width() > 0 && bounds.height() > 0)
                    val local = android.graphics.Rect()
                    assertTrue(view.getLocalVisibleRect(local))
                    view.getLocationOnScreen(point)
                    point[0] += local.centerX()
                    point[1] += local.centerY()
                }
                automation.executeShellCommand("input tap ${point[0]} ${point[1]}").use {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() }
                }
            }
            suspend fun awaitMenu(): AlertDialog = withTimeout(5_000) {
                while (dialogField.get(overlay) == null) delay(50)
                dialogField.get(overlay) as AlertDialog
            }
            suspend fun chooseFlowItem(index: Int) {
                tapView(icon)
                val menu = awaitMenu()
                val groups = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                val bounds = android.graphics.Rect()
                instrumentation.runOnMainSync { assertTrue(groups.getGlobalVisibleRect(bounds)) }
                val mustScroll = InstrumentationRegistry.getArguments().getString("requireFlowScroll") == "1"
                if (mustScroll) assertTrue("Flow category should initially be offscreen", groups.firstVisiblePosition + groups.childCount <= 4)
                repeat(3) {
                    if (groups.firstVisiblePosition + groups.childCount > 4) return@repeat
                    val location = IntArray(2)
                    instrumentation.runOnMainSync { groups.getLocationOnScreen(location) }
                    val x = location[0] + groups.width / 2
                    val start = location[1] + groups.height * 3 / 4
                    val end = location[1] + groups.height / 4
                    automation.executeShellCommand("input swipe $x $start $x $end 400").use {
                        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() }
                    }
                    delay(300)
                }
                if (mustScroll) assertTrue("Swipe should reveal the flow category", groups.firstVisiblePosition + groups.childCount > 4)
                val flow = withTimeout(5_000) {
                    var found: View? = null
                    while (found == null) { found = groups.getChildAt(4 - groups.firstVisiblePosition); if (found == null) delay(50) }
                    found
                }
                tapView(flow)
                withTimeout(5_000) { while (items.adapter.count != 2) delay(50) }
                instrumentation.runOnMainSync { items.setSelection(index) }
                val item = withTimeout(5_000) {
                    var found: View? = null
                    while (found == null) { found = items.getChildAt(index - items.firstVisiblePosition); if (found == null) delay(50) }
                    found
                }
                tapView(item)
            }
            tapView(icon)
            val cancelled = awaitMenu()
            instrumentation.runOnMainSync { cancelled.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
            withTimeout(5_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50) }
            assertTrue(recording.state.value.isRecording && !recording.state.value.isPaused)
            chooseFlowItem(1)
            withTimeout(5_000) { while (!recording.state.value.isPaused) delay(50) }
            tapView(icon)
            withTimeout(5_000) { while (recording.state.value.isPaused) delay(50) }
            chooseFlowItem(0)
            withTimeout(10_000) { while (recording.state.value.isRecording) delay(50) }
            assertTrue(recording.state.value.recordingId == id && recording.state.value.hasDraft)
            withTimeout(10_000) {
                while (true) {
                    val root = service.rootInActiveWindow
                    val isApp = try { root?.packageName?.toString() == app.packageName } finally { root?.recycle() }
                    if (isApp) break
                    delay(100)
                }
            }
            val expectedCount = app.getString(com.alipay.pi.R.string.record_step_count, recording.state.value.steps.size)
            fun contains(node: android.view.accessibility.AccessibilityNodeInfo): Boolean {
                if (node.text?.toString()?.contains(expectedCount) == true) return true
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try { if (contains(child)) return true } finally { child.recycle() }
                }
                return false
            }
            withTimeout(10_000) {
                while (true) {
                    val root = automation.rootInActiveWindow
                    val found = try { root != null && root.packageName?.toString() == app.packageName && contains(root) } finally { root?.recycle() }
                    if (found) break
                    delay(100)
                }
            }
        } finally {
            recording.discard()
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun recordingCanPauseAndStopOutsideTarget() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayLifecycle") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val recording = deps.recording()
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(recording.startTarget("com.alipay.pi.test", "background fixture", null) == RecordingStartResult.STARTED)
            val id = recording.state.value.recordingId
            assertTrue(recording.state.value.hasDraft)
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val controlsField = RecordingActionOverlay::class.java.getDeclaredField("controls").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val overlay = withTimeout(5_000) {
                while (overlayField.get(service)?.let { controlsField.get(it) } == null) delay(50)
                requireNotNull(overlayField.get(service))
            }
            val controls = controlsField.get(overlay) as ViewGroup
            val icon = (controls.getChildAt(0) as ViewGroup).getChildAt(0)
            app.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            withTimeout(10_000) {
                while (true) {
                    val root = service.rootInActiveWindow
                    val isSettings = try { root?.packageName?.toString() == "com.android.settings" } finally { root?.recycle() }
                    if (isSettings) break
                    delay(50)
                }
            }
            suspend fun openMenu(): AlertDialog {
                instrumentation.runOnMainSync { assertTrue(icon.performClick()) }
                return withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            }
            val cancelled = openMenu()
            instrumentation.runOnMainSync { cancelled.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
            assertTrue(recording.state.value.isRecording && !recording.state.value.isPaused)
            val pauseMenu = openMenu()
            instrumentation.runOnMainSync { pauseMenu.listView.performItemClick(pauseMenu.listView.getChildAt(0), 0, pauseMenu.listView.adapter.getItemId(0)) }
            assertTrue(recording.state.value.isPaused)
            val stopMenu = openMenu()
            instrumentation.runOnMainSync { stopMenu.listView.performItemClick(stopMenu.listView.getChildAt(0), 0, stopMenu.listView.adapter.getItemId(0)) }
            withTimeout(10_000) { while (recording.state.value.isRecording) delay(50) }
            assertTrue(recording.state.value.recordingId == id && recording.state.value.hasDraft)
        } finally {
            recording.discard()
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun floatingMenuHandlesAlertAndReplays() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayLifecycle") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val recording = deps.recording()
        val service = withTimeout(20_000) { while (AccessibilityCoreService.instance == null) delay(100); requireNotNull(AccessibilityCoreService.instance) }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        var caseId: String? = null
        var runId: String? = null
        suspend fun awaitText(text: String) = withTimeout(10_000) {
            while (true) {
                val snapshot = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")
                if (snapshot?.nodes?.any { it.visible && it.text == text } == true) break
                delay(50)
            }
        }
        fun openFixture() = app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("legacy_alert_fixture", "one").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(recording.startTarget("com.alipay.pi.test", "alert", null) == RecordingStartResult.STARTED)
            openFixture()
            awaitText("下一步")
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val buttonField = RecordingActionOverlay::class.java.getDeclaredField("globalButton").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val overlay = withTimeout(5_000) { while (overlayField.get(service)?.let { buttonField.get(it) } == null) delay(50); requireNotNull(overlayField.get(service)) }
            instrumentation.runOnMainSync { (buttonField.get(overlay) as Button).performClick() }
            val menu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                items.performItemClick(items.getChildAt(2), 2, items.adapter.getItemId(2))
            }
            withTimeout(10_000) { while (recording.state.value.steps.none { it.toolName == "phone_handle_alert" } && recording.state.value.isRecording) delay(50) }
            val step = recording.state.value.steps.single { it.toolName == "phone_handle_alert" }
            awaitText("clicked")
            recording.stopAndAwait()
            openFixture()
            awaitText("下一步")
            caseId = deps.tests().saveCase("alert fixture", "", listOf(step), targetPackage = "com.alipay.pi.test")
            runId = withTimeout(30_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            awaitText("clicked")
            recording.discard()
            assertTrue(recording.startTarget("com.alipay.pi.test", "ambiguous alert", null) == RecordingStartResult.STARTED)
            app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
                .putExtra("legacy_alert_fixture", "ambiguous").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            awaitText("下一步")
            awaitText("确定")
            withTimeout(5_000) { while (buttonField.get(overlay) == null) delay(50) }
            instrumentation.runOnMainSync { (buttonField.get(overlay) as Button).performClick() }
            val ambiguousMenu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val items = ambiguousMenu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                items.performItemClick(items.getChildAt(2), 2, items.adapter.getItemId(2))
            }
            withTimeout(10_000) { while (recording.state.value.isRecording) delay(50) }
            assertTrue(recording.state.value.recordingError)
            assertTrue(recording.state.value.steps.none { it.toolName == "phone_handle_alert" })
            awaitText("下一步")
            awaitText("确定")
        } finally {
            recording.discard()
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun globalPinchMenuRecordsAndReplays() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayPinch") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val service = withTimeout(20_000) {
            while (AccessibilityCoreService.instance == null) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        var caseId: String? = null
        var runId: String? = null
        fun openFixture() = app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name)
            .putExtra("pinch_fixture", true).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun awaitStatus(expected: String) = withTimeout(10_000) {
            while (RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test")?.nodes?.none { it.text == expected } != false) delay(50)
        }
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.startTarget("com.alipay.pi.test", "pinch", null) == RecordingStartResult.STARTED)
            openFixture()
            awaitStatus("pinch-in:0 out:0")
            val rejected = kotlinx.coroutines.withContext(com.alipay.pi.testing.RecordingManualTargetContext { false }) {
                deps.registry().executeTool(com.alipay.pi.skill.ToolCall("pinch-rejected", "phone_pinch", com.google.gson.JsonObject().apply {
                    addProperty("legacy_pinch_direction", "in")
                    addProperty("duration_ms", 600)
                }))
            }
            assertTrue("A changed target must reject the gesture", rejected.isError ||
                !com.google.gson.JsonParser.parseString(rejected.content).asJsonObject.get("success").asBoolean)
            awaitStatus("pinch-in:0 out:0")
            var guardChecked = false
            val rejectedPath = kotlinx.coroutines.withContext(com.alipay.pi.testing.RecordingManualTargetContext { guardChecked = true; false }) {
                deps.registry().executeTool(com.alipay.pi.skill.ToolCall("gesture-rejected", "phone_gesture", com.google.gson.JsonObject().apply {
                    add("points", com.google.gson.JsonParser.parseString("[{\"x\":200,\"y\":300},{\"x\":300,\"y\":400},{\"x\":400,\"y\":300}]"))
                    addProperty("duration_ms", 600)
                }))
            }
            assertTrue("Gesture dispatch must check the target", guardChecked)
            assertTrue("A changed target must reject the path", rejectedPath.isError ||
                !com.google.gson.JsonParser.parseString(rejectedPath.content).asJsonObject.get("success").asBoolean)
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val buttonField = RecordingActionOverlay::class.java.getDeclaredField("globalButton").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val overlay = withTimeout(5_000) {
                while (overlayField.get(service)?.let { buttonField.get(it) } == null) delay(50)
                requireNotNull(overlayField.get(service))
            }
            for ((index, expected) in listOf(4 to "pinch-in:1 out:0", 5 to "pinch-in:1 out:1")) {
                instrumentation.runOnMainSync { (buttonField.get(overlay) as Button).performClick() }
                val menu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
                instrumentation.runOnMainSync {
                    val groups = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                    groups.performItemClick(groups.getChildAt(2), 2, groups.adapter.getItemId(2))
                    val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                    items.performItemClick(null, index, items.adapter.getItemId(index))
                }
                awaitStatus(expected)
                withTimeout(10_000) { while (coordinator.state.value.steps.count { it.toolName == "phone_pinch" } < index - 3 && coordinator.state.value.isRecording) delay(50) }
            }
            val steps = coordinator.state.value.steps.filter { it.toolName == "phone_pinch" }
            assertTrue(steps.map { it.arguments["legacy_pinch_direction"] } == listOf("in", "out"))
            coordinator.stopAndAwait()
            openFixture()
            awaitStatus("pinch-in:0 out:0")
            caseId = deps.tests().saveCase("pinch fixture", "", steps, targetPackage = "com.alipay.pi.test")
            runId = withTimeout(30_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            awaitStatus("pinch-in:1 out:1")
        } finally {
            coordinator.discard()
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun globalScrollMenuRecordsAndReplays() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayLifecycle") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val service = withTimeout(20_000) {
            while (AccessibilityCoreService.instance == null) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        var savedCase: String? = null
        var savedRun: String? = null
        suspend fun snapshot(): RecordingNodeTreeSnapshot.Snapshot = withTimeout(5_000) {
            var value: RecordingNodeTreeSnapshot.Snapshot? = null
            while (value == null) { value = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test"); if (value == null) delay(50) }
            value
        }
        fun positions(s: RecordingNodeTreeSnapshot.Snapshot) = s.nodes.filter { it.visible && !it.text.isNullOrBlank() }.map { it.text to it.bounds }.toSet()
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.startTarget("com.alipay.pi.test", "global scroll", null) == RecordingStartResult.STARTED)
            app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val buttonField = RecordingActionOverlay::class.java.getDeclaredField("globalButton").apply { isAccessible = true }
            val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
            val overlay = withTimeout(5_000) {
                while (overlayField.get(service)?.let { buttonField.get(it) } == null) delay(50)
                requireNotNull(overlayField.get(service))
            }
            val before = withTimeout(5_000) {
                var value = snapshot()
                while (value.nodes.none { it.description == "scroll-fixture" }) { delay(50); value = snapshot() }
                value
            }
            instrumentation.runOnMainSync { (buttonField.get(overlay) as Button).performClick() }
            val menu = withTimeout(5_000) { while (dialogField.get(overlay) == null) delay(50); dialogField.get(overlay) as AlertDialog }
            instrumentation.runOnMainSync {
                val groups = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                groups.performItemClick(groups.getChildAt(2), 2, groups.adapter.getItemId(2))
                val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                items.performItemClick(items.getChildAt(0), 0, items.adapter.getItemId(0))
            }
            withTimeout(10_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_scroll" } && coordinator.state.value.isRecording) delay(50) }
            val scroll = coordinator.state.value.steps.single { it.toolName == "phone_scroll" }
            assertTrue(scroll.arguments["direction"] == "up")
            assertTrue("Recorded scroll must move target content", positions(before) != positions(snapshot()))
            coordinator.stopAndAwait()
            app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val replayBefore = withTimeout(5_000) {
                var value = snapshot()
                while (positions(value) != positions(before)) { delay(50); value = snapshot() }
                value
            }
            savedCase = deps.tests().saveCase("global scroll fixture", "", listOf(scroll), targetPackage = "com.alipay.pi.test")
            savedRun = withTimeout(30_000) { deps.engine().runSingleCase(requireNotNull(savedCase), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(savedRun)).single()
            org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            withTimeout(5_000) { while (positions(replayBefore) == positions(snapshot())) delay(50) }
        } finally {
            coordinator.discard()
            savedRun?.let { deps.tests().deleteRun(it) }
            savedCase?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun floatingModeSwipesTargetAndRecordsOneStep() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayLifecycle") == "1")
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRealOverlaySwipe") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val service = withTimeout(20_000) {
            while (AccessibilityCoreService.instance == null) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        var savedCase: String? = null
        var savedRun: String? = null
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.startTarget("com.alipay.pi.test", "swipe", null) == RecordingStartResult.STARTED)
            val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
            val blockerField = RecordingActionOverlay::class.java.getDeclaredField("touchBlocker").apply { isAccessible = true }
            withTimeout(5_000) {
                while ((overlayField.get(service)?.let { blockerField.get(it) } as? View)?.visibility != View.VISIBLE) delay(50)
            }
            val before = withTimeout(5_000) {
                var snapshot: RecordingNodeTreeSnapshot.Snapshot? = null
                while (snapshot == null) { snapshot = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test"); if (snapshot == null) delay(50) }
                snapshot
            }
            val metrics = app.resources.displayMetrics
            val x = metrics.widthPixels / 2
            val fromY = metrics.heightPixels * 3 / 4
            val toY = metrics.heightPixels / 3
            instrumentation.sendStatus(1, android.os.Bundle().apply { putString("overlaySwipe", "$x $fromY $x $toY") })
            withTimeout(20_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_swipe" } && coordinator.state.value.isRecording) delay(50) }
            assertTrue("Swipe must be recorded exactly once; recording=${coordinator.state.value.isRecording}, error=${coordinator.state.value.recordingError}, steps=${coordinator.state.value.steps.map { it.toolName }}", coordinator.state.value.steps.count { it.toolName == "phone_swipe" } == 1)
            delay(500)
            val after = requireNotNull(RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test"))
            fun positions(snapshot: RecordingNodeTreeSnapshot.Snapshot) = snapshot.nodes.filter { it.visible && !it.text.isNullOrBlank() }.map { it.text to it.bounds }.toSet()
            assertTrue("Target content must move", positions(before) != positions(after))
            val swipe = coordinator.state.value.steps.single { it.toolName == "phone_swipe" }
            coordinator.stopAndAwait()
            app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", ScrollFixtureActivity::class.java.name).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val replayBefore = withTimeout(5_000) {
                var value: RecordingNodeTreeSnapshot.Snapshot? = null
                while (value == null) { value = RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test"); if (value == null) delay(50) }
                value
            }
            savedCase = deps.tests().saveCase("swipe fixture", "", listOf(swipe), targetPackage = "com.alipay.pi.test")
            savedRun = withTimeout(30_000) { deps.engine().runSingleCase(requireNotNull(savedCase), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(savedRun)).single()
            org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            val replayAfter = requireNotNull(RecordingNodeTreeSnapshot.captureActive(service, "com.alipay.pi.test"))
            assertTrue("Replayed swipe must move target content", positions(replayBefore) != positions(replayAfter))
        } finally {
            coordinator.discard()
            savedRun?.let { deps.tests().deleteRun(it) }
            savedCase?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }

    @Test fun selectNodeBeforeChoosingAssertion() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayLifecycle") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val service = withTimeout(20_000) {
            while (AccessibilityCoreService.instance == null) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val settings = service.soloPiSettingsRepository
        val previous = settings.settingsFlow.first().automationFloatingControls
        val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
        val controlsField = RecordingActionOverlay::class.java.getDeclaredField("controls").apply { isAccessible = true }
        val blockerField = RecordingActionOverlay::class.java.getDeclaredField("touchBlocker").apply { isAccessible = true }
        val pickerField = RecordingActionOverlay::class.java.getDeclaredField("picker").apply { isAccessible = true }
        val pickerViewField = RecordingNodePickerOverlay::class.java.getDeclaredField("view").apply { isAccessible = true }
        val dialogField = RecordingActionOverlay::class.java.getDeclaredField("dialog").apply { isAccessible = true }
        var savedCase: String? = null
        var savedRun: String? = null
        var failedCase: String? = null
        var failedRun: String? = null
        try {
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.startTarget("com.android.settings", "fixture", null) == RecordingStartResult.STARTED)
            val overlay = withTimeout(5_000) {
                while (overlayField.get(service)?.let { controlsField.get(it) } == null) delay(50)
                requireNotNull(overlayField.get(service))
            }
            val modePanel = controlsField.get(overlay) as ViewGroup
            val modeHeader = modePanel.getChildAt(0) as ViewGroup
            val modeIcon = modeHeader.getChildAt(0)
            val pause = RecordingActionOverlay::class.java.getDeclaredField("pauseButton").apply { isAccessible = true }.get(overlay) as Button
            suspend fun awaitBlocker(visibility: Int) = withTimeout(5_000) {
                while ((blockerField.get(overlay) as? View)?.visibility != visibility) delay(50)
            }
            awaitBlocker(View.VISIBLE)
            android.util.Log.i("AutomationOverlayFixture", "initial blocker visible")
            if (InstrumentationRegistry.getArguments().getString("disposableWindowRecheck") == "1") {
                val foregroundField = RecordingActionOverlay::class.java.getDeclaredField("foregroundPackage").apply { isAccessible = true }
                val originalForeground = foregroundField.get(overlay)
                val simulated = java.util.concurrent.atomic.AtomicReference<String?>(null)
                try {
                    instrumentation.runOnMainSync {
                        foregroundField.set(overlay, { simulated.get() })
                        (overlay as RecordingActionOverlay).onWindowChanged()
                    }
                    awaitBlocker(View.GONE)
                    delay(2_000)
                    simulated.set("com.example.other")
                    delay(1_000)
                    assertTrue("A different foreground app must not be intercepted", (blockerField.get(overlay) as View).visibility == View.GONE)
                    simulated.set("com.android.settings")
                    withTimeout(7_000) { while ((blockerField.get(overlay) as View).visibility != View.VISIBLE) delay(50) }
                } finally {
                    instrumentation.runOnMainSync { foregroundField.set(overlay, originalForeground); (overlay as RecordingActionOverlay).onWindowChanged() }
                }
            }
            instrumentation.runOnMainSync { pause.performClick() }
            awaitBlocker(View.GONE)
            assertTrue(coordinator.state.value.isPaused)
            assertTrue(pause.contentDescription == app.getString(com.alipay.pi.R.string.record_overlay_resume))
            instrumentation.runOnMainSync { pause.performClick() }
            awaitBlocker(View.VISIBLE)
            assertFalse(coordinator.state.value.isPaused)
            android.util.Log.i("AutomationOverlayFixture", "pause and resume passed")
            assertTrue(pause.contentDescription == app.getString(com.alipay.pi.R.string.record_overlay_pause))
            val blocker = blockerField.get(overlay) as View
            val actionGate = coordinator.javaClass.getDeclaredField("manualActionGate").apply { isAccessible = true }.get(coordinator) as RecordingManualActionGate
            val recordingId = requireNotNull(coordinator.state.value.recordingId)
            instrumentation.runOnMainSync {
                val now = SystemClock.uptimeMillis()
                MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 200f, 400f, 0).also { blocker.dispatchTouchEvent(it); it.recycle() }
                assertTrue(actionGate.isActive(recordingId))
                MotionEvent.obtain(now, now + 1, MotionEvent.ACTION_CANCEL, 200f, 400f, 0).also { blocker.dispatchTouchEvent(it); it.recycle() }
                assertFalse(actionGate.isActive(recordingId))
            }
            val home = (0 until modeHeader.childCount).map { modeHeader.getChildAt(it) }
                .first { it.contentDescription == app.getString(com.alipay.pi.R.string.automation_overlay_open_app) }
            instrumentation.runOnMainSync { home.performClick() }
            awaitBlocker(View.GONE)
            assertTrue(coordinator.state.value.isRecording)
            app.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            awaitBlocker(View.VISIBLE)
            android.util.Log.i("AutomationOverlayFixture", "target restored")
            val globalButton = RecordingActionOverlay::class.java.getDeclaredField("globalButton").apply { isAccessible = true }.get(overlay) as Button
            instrumentation.runOnMainSync { assertTrue(globalButton.performClick()) }
            val globalMenu = withTimeout(5_000) {
                while (dialogField.get(overlay) == null) delay(50)
                dialogField.get(overlay) as AlertDialog
            }
            if (InstrumentationRegistry.getArguments().getString("globalMenuVisualCapture") == "1") {
                instrumentation.sendStatus(1, android.os.Bundle().apply { putString("globalMenuVisual", "READY") })
                delay(15_000)
            }
            instrumentation.runOnMainSync {
                val groups = globalMenu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                val items = globalMenu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                assertTrue(globalMenu.window!!.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND == 0)
                org.junit.Assert.assertEquals(1, groups.dividerHeight)
                org.junit.Assert.assertEquals(1, items.dividerHeight)
                assertTrue(groups.adapter.count == 5)
                groups.performItemClick(groups.getChildAt(3), 3, groups.adapter.getItemId(3))
                assertTrue(items.adapter.count == 2)
                globalMenu.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            awaitBlocker(View.VISIBLE)
            assertFalse(actionGate.isActive(recordingId))
            val snapshot = withTimeout(5_000) {
                var found: RecordingNodeTreeSnapshot.Snapshot? = null
                while (found == null) { found = RecordingNodeTreeSnapshot.captureActive(service, "com.android.settings"); if (found == null) delay(50) }
                found
            }
            val candidate = snapshot.nodes.asSequence().mapNotNull { n ->
                val b = n.bounds
                val x = (b.left + b.right) / 2
                val y = (b.top + b.bottom) / 2
                val selected = RecordingNodeSelectionPolicy.select(snapshot.nodes, x, y)
                selected?.takeIf { it.node.bounds.top < 250 && listOf(it.node.text, it.node.description, it.node.resourceId).firstOrNull { value -> value != null }?.isNotBlank() == true }?.let { Triple(x, y, it) }
            }.first()
            val nodeButton = RecordingActionOverlay::class.java.getDeclaredField("nodeButton").apply { isAccessible = true }.get(overlay) as Button
            val panel = controlsField.get(overlay) as ViewGroup
            assertTrue(panel.getChildAt(1).visibility == View.GONE)
            val beforeCancel = coordinator.state.value.steps
            instrumentation.runOnMainSync { assertTrue(nodeButton.performClick()) }
            val picker = requireNotNull(pickerField.get(overlay))
            val cancelView = withTimeout(5_000) {
                while (pickerViewField.get(picker) == null) delay(50)
                pickerViewField.get(picker) as ViewGroup
            }
            instrumentation.runOnMainSync { assertTrue(cancelView.getChildAt(0).performClick()) }
            withTimeout(5_000) { while (pickerViewField.get(picker) != null) delay(50) }
            assertTrue("Cancelled node selection must not add a step", coordinator.state.value.steps == beforeCancel)
            android.util.Log.i("AutomationOverlayFixture", "picker cancellation passed")
            delay(400)
            val targetBlocker = withTimeout(5_000) {
                while ((blockerField.get(overlay) as? View)?.visibility != View.VISIBLE) delay(50)
                blockerField.get(overlay) as View
            }
            assertTrue("Action menu must follow the node selection", dialogField.get(overlay) == null)
            if (InstrumentationRegistry.getArguments().getString("disposableRealOverlayTouch") == "1") {
                instrumentation.sendStatus(1, android.os.Bundle().apply { putString("overlayTouch", "${candidate.first},${candidate.second}") })
            } else instrumentation.runOnMainSync {
                val now = SystemClock.uptimeMillis()
                MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, candidate.first.toFloat(), candidate.second.toFloat(), 0).also { targetBlocker.dispatchTouchEvent(it); it.recycle() }
                MotionEvent.obtain(now, now + 1, MotionEvent.ACTION_UP, candidate.first.toFloat(), candidate.second.toFloat(), 0).also { targetBlocker.dispatchTouchEvent(it); it.recycle() }
            }
            val menu = withTimeout(if (InstrumentationRegistry.getArguments().getString("disposableRealOverlayTouch") == "1") 20_000 else 5_000) {
                while (dialogField.get(overlay) == null) delay(50)
                dialogField.get(overlay) as AlertDialog
            }
            val highlight = RecordingActionOverlay::class.java.getDeclaredField("nodeHighlight").apply { isAccessible = true }.get(overlay)
            val highlightView = RecordingNodeHighlightOverlay::class.java.getDeclaredField("view").apply { isAccessible = true }
            assertNotNull("A selected node must be highlighted while its menu is open", highlightView.get(highlight))
            val metrics = app.resources.displayMetrics
            withTimeout(5_000) { while (menu.window!!.attributes.width != minOf(metrics.widthPixels, (260 * metrics.density).toInt())) delay(50) }
            assertTrue(menu.window!!.attributes.height == minOf(metrics.heightPixels, (440 * metrics.density).toInt()))
            if (InstrumentationRegistry.getArguments().getString("menuVisualCapture") == "1") {
                instrumentation.sendStatus(1, android.os.Bundle().apply { putString("menuVisual", "READY") })
                delay(15_000)
            }
            android.util.Log.i("AutomationOverlayFixture", "node menu shown")
            assertTrue("Selecting a node must not add a direct-action step", coordinator.state.value.steps == beforeCancel)
            val testScroll = InstrumentationRegistry.getArguments().getString("disposableScrollAssertion") == "1"
            val testNodeCheck = InstrumentationRegistry.getArguments().getString("disposableNodeCheck") == "1"
            var assertionStep: com.alipay.pi.data.model.TestStep? = null
            var scrollBaseline: Set<Pair<String?, RecordingNodeSelectionPolicy.Bounds>>? = null
            if (!testScroll) {
            instrumentation.runOnMainSync {
                val groups = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                groups.performItemClick(groups.getChildAt(3), 3, groups.adapter.getItemId(3))
                val items = menu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                val itemIndex = if (testNodeCheck) 3 else 0
                items.performItemClick(items.getChildAt(itemIndex), itemIndex, items.adapter.getItemId(itemIndex))
            }
            withTimeout(5_000) { while (highlightView.get(highlight) != null) delay(50) }
            val assertion = withTimeout(5_000) {
                while (dialogField.get(overlay) == null || dialogField.get(overlay) === menu) delay(50)
                dialogField.get(overlay) as AlertDialog
            }
            fun findEdit(view: View): EditText? {
                if (view is EditText) return view
                if (view is ViewGroup) for (i in 0 until view.childCount) findEdit(view.getChildAt(i))?.let { return it }
                return null
            }
            val node = candidate.third.node
            val expected = node.text ?: node.description ?: requireNotNull(node.resourceId)
            instrumentation.runOnMainSync {
                requireNotNull(findEdit(assertion.window!!.decorView)).setText(if (testNodeCheck) "${'$'}{node.text}=${'$'}{node.text}" else expected)
                assertion.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            val assertionTool = if (testNodeCheck) "solopi_check" else "solopi_assert_node"
            withTimeout(5_000) { while (coordinator.state.value.steps.none { it.toolName == assertionTool }) delay(50) }
            android.util.Log.i("AutomationOverlayFixture", "assertion recorded")
            assertionStep = coordinator.state.value.steps.single { it.toolName == assertionTool }
            } else {
                instrumentation.runOnMainSync { menu.getButton(AlertDialog.BUTTON_NEGATIVE).performClick() }
            }
            if (testScroll) {
            val scrollSnapshot = withTimeout(5_000) {
                var value: RecordingNodeTreeSnapshot.Snapshot? = null
                while (value == null) { value = RecordingNodeTreeSnapshot.captureActive(service, "com.android.settings"); if (value == null) delay(50) }
                value
            }
            val scrollTarget = scrollSnapshot.nodes.asSequence().filter { it.scrollable }.mapNotNull { node ->
                val x = (node.bounds.left + node.bounds.right) / 2
                val y = (node.bounds.top + node.bounds.bottom) / 2
                RecordingNodeSelectionPolicy.selectScrollable(scrollSnapshot.nodes, x, y)?.let { Triple(x, y, it) }
            }.first()
            val visibleBeforeScroll = scrollSnapshot.nodes.filter { it.visible && !it.text.isNullOrBlank() }.map { it.text to it.bounds }.toSet()
            scrollBaseline = visibleBeforeScroll
            val menuSelection = requireNotNull(RecordingNodeSelectionPolicy.selectForMenu(scrollSnapshot.nodes, scrollTarget.first, scrollTarget.second))
            awaitBlocker(View.VISIBLE)
            instrumentation.runOnMainSync {
                val now = SystemClock.uptimeMillis()
                MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, scrollTarget.first.toFloat(), scrollTarget.second.toFloat(), 0).also { targetBlocker.dispatchTouchEvent(it); it.recycle() }
                MotionEvent.obtain(now, now + 1, MotionEvent.ACTION_UP, scrollTarget.first.toFloat(), scrollTarget.second.toFloat(), 0).also { targetBlocker.dispatchTouchEvent(it); it.recycle() }
            }
            val scrollMenu = withTimeout(5_000) {
                while (dialogField.get(overlay) == null) delay(50)
                dialogField.get(overlay) as AlertDialog
            }
            instrumentation.runOnMainSync {
                val index = if (menuSelection.onlyScrollable) 0 else 2
                val groups = scrollMenu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_groups")
                groups.performItemClick(groups.getChildAt(index), index, groups.adapter.getItemId(index))
                val items = scrollMenu.window!!.decorView.findViewWithTag<android.widget.ListView>("recording_action_items")
                assertTrue("The scroll group must expose four directions and gesture drawing", items.adapter.count == 5)
                val directionIndex = 0
                items.performItemClick(items.getChildAt(directionIndex), directionIndex, items.adapter.getItemId(directionIndex))
            }
            withTimeout(15_000) { while (coordinator.state.value.steps.none { it.toolName == "phone_scroll" }) delay(50) }
            android.util.Log.i("AutomationOverlayFixture", "scroll recorded")
            org.junit.Assert.assertEquals(1, coordinator.state.value.steps.count { it.toolName == "phone_scroll" })
            withTimeout(5_000) {
                while (true) {
                    val after = RecordingNodeTreeSnapshot.captureActive(service, "com.android.settings")
                    if (after != null && after.nodes.filter { it.visible && !it.text.isNullOrBlank() }.map { it.text to it.bounds }.toSet() != visibleBeforeScroll) break
                    delay(50)
                }
            }
            }
            coordinator.stopAndAwait()
            if (testScroll) {
                app.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
                withTimeout(5_000) { while (RecordingNodeTreeSnapshot.captureActive(service, "com.android.settings") == null) delay(50) }
                if (InstrumentationRegistry.getArguments().getString("disposableScrollReplay") == "1") {
                    val baseline = requireNotNull(scrollBaseline)
                    suspend fun visible(): Set<Pair<String?, RecordingNodeSelectionPolicy.Bounds>>? = RecordingNodeTreeSnapshot.captureActive(service, "com.android.settings")
                        ?.nodes?.filter { it.visible && !it.text.isNullOrBlank() }?.map { it.text to it.bounds }?.toSet()
                    withTimeout(10_000) { while (visible() != baseline) delay(50) }
                    val scroll = coordinator.state.value.steps.single { it.toolName == "phone_scroll" }
                    savedCase = deps.tests().saveCase("node scroll fixture", "", listOf(scroll), targetPackage = "com.android.settings")
                    savedRun = withTimeout(30_000) { deps.engine().runSingleCase(requireNotNull(savedCase), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                    val report = deps.tests().getReportsByRun(requireNotNull(savedRun)).single()
                    org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
                    withTimeout(5_000) { while (visible()?.let { it != baseline } != true) delay(50) }
                }
            }
            if (assertionStep != null) {
                savedCase = deps.tests().saveCase("node assertion fixture", "", listOf(assertionStep), targetPackage = "com.android.settings")
                savedRun = withTimeout(30_000) { deps.engine().runSingleCase(requireNotNull(savedCase), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                val report = deps.tests().getReportsByRun(requireNotNull(savedRun)).single()
                org.junit.Assert.assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
                if (testNodeCheck) {
                    val failingStep = assertionStep.copy(arguments = assertionStep.arguments +
                        ("expression" to "${'$'}{node.text}!=${'$'}{node.text}"))
                    failedCase = deps.tests().saveCase("node check failure fixture", "", listOf(failingStep), targetPackage = "com.android.settings")
                    failedRun = withTimeout(30_000) { deps.engine().runSingleCase(requireNotNull(failedCase), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
                    val failure = deps.tests().getReportsByRun(requireNotNull(failedRun)).single()
                    org.junit.Assert.assertEquals(TestStatus.ABORTED, failure.status)
                    assertTrue(failure.errorMsg.orEmpty(), failure.errorMsg.orEmpty().contains("Check failed"))
                }
            }
        } finally {
            coordinator.discard()
            failedRun?.let { deps.tests().deleteRun(it) }
            failedCase?.let { deps.tests().deleteCase(it) }
            savedRun?.let { deps.tests().deleteRun(it) }
            savedCase?.let { deps.tests().deleteCase(it) }
            settings.updateSetting { it.copy(automationFloatingControls = previous) }
        }
    }
    @Test fun recordingControlsReturnAfterServiceInterrupt() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableOverlayLifecycle") == "1")
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val coordinator = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).recording()
        val service = withTimeout(20_000) {
            while (AccessibilityCoreService.instance == null) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val overlayField = AccessibilityCoreService::class.java.getDeclaredField("recordingActionOverlay").apply { isAccessible = true }
        val controlsField = RecordingActionOverlay::class.java.getDeclaredField("controls").apply { isAccessible = true }
        val settings = service.soloPiSettingsRepository
        val original = settings.settingsFlow.first().automationFloatingControls
        suspend fun awaitControls(present: Boolean) = withTimeout(5_000) {
            while ((overlayField.get(service)?.let { controlsField.get(it) } != null) != present) delay(50)
        }
        assertFalse(coordinator.state.value.isRecording || coordinator.state.value.hasDraft)
        try {
            settings.updateSetting { it.copy(automationFloatingControls = false) }
            assertTrue(coordinator.startTarget("com.android.settings", "fixture", null) == RecordingStartResult.STARTED)
            assertFalse(coordinator.state.value.floatingControlsEnabled)
            coordinator.discard()
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.startTarget("com.android.settings", "fixture", null, rawTouchMode = true) == RecordingStartResult.FLOATING_RAW_CONFLICT)
            assertFalse(coordinator.state.value.isRecording)
            assertTrue(coordinator.startTarget("com.android.settings", "fixture", null) == RecordingStartResult.STARTED)
            assertTrue(coordinator.state.value.floatingControlsEnabled)
            awaitControls(true)
            val uncertainId = requireNotNull(coordinator.state.value.recordingId)
            assertTrue(coordinator.beginManualAction(uncertainId))
            val uncertainStep = com.alipay.pi.data.model.TestStep(toolName = "phone_press_back")
            assertTrue(coordinator.dispatchManualAction(uncertainId, uncertainStep, settle = { true },
                dispatch = { com.alipay.pi.testing.ManualDispatchResult.UNCERTAIN }) == com.alipay.pi.testing.ManualDispatchResult.UNCERTAIN)
            withTimeout(5_000) { while ((controlsField.get(requireNotNull(overlayField.get(service))) as View).visibility != View.VISIBLE) delay(50) }
            assertTrue(coordinator.state.value.isRecording && coordinator.state.value.isPaused)
            assertTrue(coordinator.resumeRecording(uncertainId))
            coordinator.discard()
            settings.updateSetting { it.copy(automationFloatingControls = false) }
            assertTrue(coordinator.start("com.alipay.pi.test", floatingControlsEnabled = false))
            delay(500)
            assertTrue(overlayField.get(service)?.let { controlsField.get(it) } == null)
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            delay(500)
            assertTrue("Changing the setting must not alter an active session", overlayField.get(service)?.let { controlsField.get(it) } == null)
            coordinator.discard()
            assertTrue(coordinator.start("com.alipay.pi.test", floatingControlsEnabled = true))
            awaitControls(true)
            settings.updateSetting { it.copy(automationFloatingControls = false) }
            delay(500)
            assertNotNull("Controls remain until this session ends", controlsField.get(requireNotNull(overlayField.get(service))))
            instrumentation.runOnMainSync { service.onInterrupt() }
            assertFalse(coordinator.state.value.isRecording)
            assertTrue(coordinator.state.value.recordingError)
            awaitControls(false)
            coordinator.discard()
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            assertTrue(coordinator.start("com.alipay.pi.test", floatingControlsEnabled = true))
            awaitControls(true)
            val overlay = requireNotNull(overlayField.get(service))
            assertNotNull(overlay)
            val button = RecordingActionOverlay::class.java.getDeclaredField("nodeButton").apply { isAccessible = true }.get(overlay) as Button
            val controls = controlsField.get(overlay) as ViewGroup
            val drag = (controls.getChildAt(0) as ViewGroup).getChildAt(0)
            val gate = coordinator.javaClass.getDeclaredField("manualActionGate").apply { isAccessible = true }.get(coordinator) as RecordingManualActionGate
            val id = requireNotNull(coordinator.state.value.recordingId)
            instrumentation.runOnMainSync {
                assertTrue((controls.getChildAt(1)).visibility == View.GONE)
                val header = controls.getChildAt(0) as ViewGroup
                val home = (0 until header.childCount).map { header.getChildAt(it) }
                    .first { it.contentDescription == app.getString(com.alipay.pi.R.string.automation_overlay_open_app) }
                assertTrue(home.performClick())
                assertTrue(coordinator.state.value.isRecording)
                val now = SystemClock.uptimeMillis()
                MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0).also {
                    button.dispatchTouchEvent(it); it.recycle()
                }
                assertTrue("Touch must be isolated from the initial press", gate.isActive(id))
                MotionEvent.obtain(now, now + 1, MotionEvent.ACTION_CANCEL, 10f, 10f, 0).also {
                    button.dispatchTouchEvent(it); it.recycle()
                }
                assertFalse("Cancelled touch must release the isolation", gate.isActive(id))
                val later = SystemClock.uptimeMillis()
                MotionEvent.obtain(later, later, MotionEvent.ACTION_DOWN, 10f, 10f, 0).also {
                    button.dispatchTouchEvent(it); it.recycle()
                }
                MotionEvent.obtain(later, later + 1, MotionEvent.ACTION_MOVE, -100f, -100f, 0).also {
                    button.dispatchTouchEvent(it); it.recycle()
                }
                MotionEvent.obtain(later, later + 1, MotionEvent.ACTION_UP, -100f, -100f, 0).also {
                    button.dispatchTouchEvent(it); it.recycle()
                }
            }
            withTimeout(5_000) { while (gate.isActive(id)) delay(50) }
        } finally {
            coordinator.discard()
            settings.updateSetting { it.copy(automationFloatingControls = original) }
        }
    }
}
