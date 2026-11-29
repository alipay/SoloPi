package com.alipay.pi.testing

import kotlinx.coroutines.runBlocking

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.service.adb.AdbManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingWorkflowOwnershipInstrumentedTest {
    @Test fun unknownOnlyDraftCanBeRepairedInRecordingUi() = kotlinx.coroutines.runBlocking {
        val app = ApplicationProvider.getApplicationContext<com.alipay.pi.QwenPawApplication>()
        val dependencies = dagger.hilt.android.EntryPointAccessors.fromApplication(app, com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java)
        val coordinator = dependencies.recording()
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val fullReplay = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("disposableManualScrollReplay") == "1"
        val automation = if (fullReplay) instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES) else instrumentation.uiAutomation
        val caseName = "manual-scroll-${java.util.UUID.randomUUID()}"
        var caseId: String? = null
        var runId: String? = null
        fun find(node: android.view.accessibility.AccessibilityNodeInfo?, label: String): android.view.accessibility.AccessibilityNodeInfo? {
            node ?: return null
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (i in 0 until node.childCount) {
                val found = find(node.getChild(i), label)
                if (found != null) { node.recycle(); return found }
            }
            node.recycle()
            return null
        }
        suspend fun click(label: String) = kotlinx.coroutines.withTimeout(10_000) {
            while (true) {
                val node = find(automation.rootInActiveWindow, label)
                if (node != null) {
                    val parent = node.parent
                    val clicked = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) ||
                        parent?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
                    parent?.recycle(); node.recycle()
                    if (clicked) break
                }
                kotlinx.coroutines.delay(100)
            }
        }
        try {
            if (fullReplay) {
                app.startActivity(android.content.Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                for (command in listOf("settings delete secure enabled_accessibility_services", "settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService", "settings put secure accessibility_enabled 1")) {
                    automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
                }
                kotlinx.coroutines.withTimeout(20_000) { while (!com.alipay.pi.service.accessibility.AccessibilityCoreService.isRunning()) kotlinx.coroutines.delay(100) }
            }
            assertTrue(coordinator.start(if (fullReplay) "com.alipay.pi.test" else "com.example.target", suggestedName = caseName))
            val session = DirectRecordingCoordinator::class.java.getDeclaredField("session").apply { isAccessible = true }.get(coordinator) as DirectRecordingSession
            session.accept(DirectInteraction(DirectInteractionType.SCROLL, if (fullReplay) "com.alipay.pi.test" else "com.example.target", 200))
            coordinator.stop()
            app.startActivity(android.content.Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            click(app.getString(com.alipay.pi.R.string.record_add_scroll))
            click(app.getString(if (fullReplay) com.alipay.pi.R.string.record_scroll_up else com.alipay.pi.R.string.record_scroll_down))
            assertEquals(if (fullReplay) "up" else "down", coordinator.state.value.steps.single().arguments["direction"])
            assertEquals(1, coordinator.state.value.unknownScrollCount)
            if (fullReplay) {
                click(app.getString(com.alipay.pi.R.string.common_save))
                kotlinx.coroutines.withTimeout(10_000) {
                    while (caseId == null) {
                        caseId = dependencies.tests().getAllCases().singleOrNull { it.name == caseName }?.id
                        if (caseId == null) kotlinx.coroutines.delay(100)
                    }
                }
                app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .putExtra("list_scroll_fixture", true).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
                kotlinx.coroutines.withTimeout(10_000) {
                    while (true) {
                        val node = find(automation.rootInActiveWindow, "Virtual item 0")
                        if (node != null) { node.recycle(); break }
                        kotlinx.coroutines.delay(100)
                    }
                }
                runId = dependencies.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false,
                    options = ReplayOptions(restartApp = false))
                val report = dependencies.tests().getReportsByRun(requireNotNull(runId)).single()
                assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
                val first = find(automation.rootInActiveWindow, "Virtual item 0")
                assertNull("replay must move the list", first)
            }
        } finally {
            coordinator.discard()
            runId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
        }
    }

    @Test fun emptyWorkflowDraftRetainsSkippedScrollStatus() = kotlinx.coroutines.runBlocking {
        val app = ApplicationProvider.getApplicationContext<com.alipay.pi.QwenPawApplication>()
        val dependencies = dagger.hilt.android.EntryPointAccessors.fromApplication(app, com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java)
        val coordinator = dependencies.recording()
        val workflow = dependencies.workflow()
        try {
            assertTrue(coordinator.start("com.example.target", workflowSessionId = "skipped-fixture"))
            val session = DirectRecordingCoordinator::class.java.getDeclaredField("session").apply { isAccessible = true }.get(coordinator) as DirectRecordingSession
            session.accept(DirectInteraction(DirectInteractionType.SCROLL, "com.example.target", 200))
            val stop = workflow.execute("solopi://startaction/record?recordMode=stop&sessionId=skipped-fixture")
            assertFalse(stop.success)
            val status = workflow.execute("solopi://startaction/record?recordMode=status&sessionId=skipped-fixture")
            assertTrue(status.message, status.success)
            assertEquals("draft", status.status)
            assertEquals(1, status.data.get("unknownScrollCount").asInt)
        } finally { coordinator.discard() }
    }

    @Test fun recordingToolReportsSkippedScrollsAfterSaving() = kotlinx.coroutines.runBlocking {
        val app = ApplicationProvider.getApplicationContext<com.alipay.pi.QwenPawApplication>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(app, com.alipay.pi.data.db.AppDatabase::class.java).build()
        val root = java.io.File(app.cacheDir, "record-status-${java.util.UUID.randomUUID()}").apply { check(mkdir()) }
        val coordinator = DirectRecordingCoordinator(app, TestOperationGate(), app.adbManager)
        val repository = com.alipay.pi.data.repository.TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), com.google.gson.Gson(), EvidenceStorage(root))
        val engine = dagger.hilt.android.EntryPointAccessors.fromApplication(app, com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java).engine()
        val skill = com.alipay.pi.skill.builtin.TestRunSkill(repository, engine, coordinator, com.google.gson.Gson())
        fun call(name: String) = com.alipay.pi.skill.ToolCall("fixture", name, com.google.gson.JsonObject())
        try {
            assertTrue(coordinator.start("com.example.target"))
            val session = DirectRecordingCoordinator::class.java.getDeclaredField("session").apply { isAccessible = true }.get(coordinator) as DirectRecordingSession
            session.accept(DirectInteraction(DirectInteractionType.WINDOW_CHANGE, "com.example.target", 100))
            session.accept(DirectInteraction(DirectInteractionType.SCROLL, "com.example.target", 200))
            val status = com.google.gson.JsonParser.parseString(skill.execute(call("get_test_case_recording_status")).content).asJsonObject
            assertEquals(1, status.get("unknownScrollCount").asInt)
            val stopped = com.google.gson.JsonParser.parseString(skill.execute(call("stop_test_case_recording")).content).asJsonObject
            assertTrue(stopped.get("success").asBoolean)
            assertEquals(1, stopped.getAsJsonObject("completedRecording").get("unknownScrollCount").asInt)
            assertEquals("idle", stopped.getAsJsonObject("recording").get("status").asString)
        } finally { coordinator.discard(); db.close(); root.deleteRecursively() }
    }

    @Test fun mismatchedSessionCannotStopOrReplaceAnUnsavedDraft() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val coordinator = DirectRecordingCoordinator(context, TestOperationGate(), AdbManager(context))
        try {
            assertTrue(coordinator.start("com.example.target", "Fixture", "Intent", workflowSessionId = "session-a"))
            val field = DirectRecordingCoordinator::class.java.getDeclaredField("session").apply { isAccessible = true }
            val session = field.get(coordinator) as DirectRecordingSession
            session.accept(DirectInteraction(DirectInteractionType.WINDOW_CHANGE, "com.example.target", 100L))
            assertNull(coordinator.stopWorkflow("session-b"))
            assertTrue(coordinator.state.value.isRecording)
            val stopped = coordinator.stopWorkflow("session-a")!!
            assertEquals("session-a", stopped.workflowSessionId)
            assertEquals("Fixture", stopped.suggestedName)
            assertTrue(stopped.hasDraft)
            assertFalse(coordinator.start("com.example.other"))
            coordinator.discardWorkflow("session-b")
            assertTrue(coordinator.state.value.hasDraft)
            coordinator.discardWorkflow("session-a")
            assertFalse(coordinator.state.value.hasDraft)
            assertTrue(coordinator.start("com.example.other"))
        } finally { coordinator.discard() }
    }
}
