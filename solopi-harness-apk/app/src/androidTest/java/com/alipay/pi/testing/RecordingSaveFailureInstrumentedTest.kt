package com.alipay.pi.testing

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.R
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.ui.UiMessage
import com.alipay.pi.ui.test.TestViewModel
import dagger.hilt.android.EntryPointAccessors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingSaveFailureInstrumentedTest {
    @Test fun failedBatchImportShowsErrorAndRollsBackAllCases() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecordingSave") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val activity = instrumentation.startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as ComponentActivity
        lateinit var viewModel: TestViewModel
        val names = listOf("import-rollback-fixture-a", "import-rollback-fixture-b")
        try {
            instrumentation.runOnMainSync { viewModel = ViewModelProvider(activity)[TestViewModel::class.java] }
            val ids = names.map { deps.tests().saveCase(it, "", listOf(com.alipay.pi.data.model.TestStep(toolName = "phone_press_back"))) }
            val json = deps.tests().exportCases(ids)
            ids.forEach { deps.tests().deleteCase(it) }
            deps.database().openHelper.writableDatabase.execSQL("CREATE TRIGGER import_fixture_fail BEFORE INSERT ON test_cases WHEN NEW.name = 'import-rollback-fixture-b' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            instrumentation.runOnMainSync { viewModel.importCases(json, LegacySoloPiCrypto.DEFAULT_SEED) }
            withTimeout(10_000) {
                while ((viewModel.toast.value as? UiMessage.Resource)?.resId != R.string.test_case_import_failed) delay(50)
            }
            val message = viewModel.toast.value as UiMessage.Resource
            assertEquals(R.string.test_case_import_storage_failed, (message.args.single() as UiMessage.Resource).resId)
            names.forEach { assertTrue(deps.tests().findCasesByName(it).isEmpty()) }
        } finally {
            deps.database().openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS import_fixture_fail")
            names.forEach { name -> deps.tests().findCasesByName(name).forEach { deps.tests().deleteCase(it.id) } }
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
    @Test fun cancellationDuringSkillSaveDoesNotReportNormalResultOrDiscardDraft() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecordingSave") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returnedNormally = AtomicBoolean(false)
        var locker: Thread? = null
        try {
            check(coordinator.start("com.example.fixture", suggestedName = "save-cancel-fixture"))
            val session = coordinator.javaClass.getDeclaredField("session").apply { isAccessible = true }.get(coordinator) as DirectRecordingSession
            session.accept(DirectInteraction(DirectInteractionType.WINDOW_CHANGE, "com.example.fixture", 100))
            session.accept(DirectInteraction(DirectInteractionType.CLICK, "com.example.fixture", 200, text = "target"))
            locker = Thread { deps.database().runInTransaction { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) } }.apply { start() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val skill = requireNotNull(deps.registry().getSkillById("builtin_test_run"))
            val save = async(Dispatchers.Default) {
                skill.execute(com.alipay.pi.skill.ToolCall("fixture", "stop_test_case_recording", com.google.gson.JsonObject()))
                returnedNormally.set(true)
            }
            withTimeout(5_000) { while (coordinator.state.value.isRecording) delay(10) }
            delay(200)
            save.cancel()
            release.countDown(); locker.join(10_000)
            withTimeout(10_000) { save.join() }
            assertFalse("Cancellation must not return a normal result", returnedNormally.get())
            assertTrue(coordinator.state.value.hasDraft)
        } finally {
            release.countDown(); locker?.join(10_000)
            coordinator.discard()
            deps.tests().findCasesByName("save-cancel-fixture").forEach { deps.tests().deleteCase(it.id) }
        }
    }
    @Test fun skillSaveDoesNotDiscardDraftEditedDuringWrite() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecordingSave") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var locker: Thread? = null
        var caseId: String? = null
        try {
            check(coordinator.start("com.example.fixture"))
            val session = coordinator.javaClass.getDeclaredField("session").apply { isAccessible = true }.get(coordinator) as DirectRecordingSession
            session.accept(DirectInteraction(DirectInteractionType.WINDOW_CHANGE, "com.example.fixture", 100))
            session.accept(DirectInteraction(DirectInteractionType.CLICK, "com.example.fixture", 200, text = "target"))
            val initialCount = coordinator.state.value.steps.size
            assertTrue(initialCount > 0)
            locker = Thread { deps.database().runInTransaction { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) } }.apply { start() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val skill = requireNotNull(deps.registry().getSkillById("builtin_test_run"))
            val result = async(Dispatchers.Default) {
                skill.execute(com.alipay.pi.skill.ToolCall("fixture", "stop_test_case_recording", com.google.gson.JsonObject()))
            }
            withTimeout(5_000) { while (coordinator.state.value.isRecording) delay(10) }
            delay(200)
            coordinator.addDraftScroll("down")
            release.countDown(); locker.join(10_000)
            val finished = withTimeout(10_000) { result.await() }
            assertFalse(finished.content, finished.isError)
            val response = com.google.gson.JsonParser.parseString(finished.content).asJsonObject
            caseId = response.get("caseId").asString
            assertEquals(initialCount + 1, coordinator.state.value.steps.size)
            assertEquals(initialCount, deps.tests().getSteps(requireNotNull(caseId)).size)
        } finally {
            release.countDown(); locker?.join(10_000)
            coordinator.discard()
            caseId?.let { deps.tests().deleteCase(it) }
        }
    }
    @Test fun workflowSaveDoesNotDiscardDraftEditedDuringWrite() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecordingSave") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val db = deps.database()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var locker: Thread? = null
        var caseId: String? = null
        try {
            check(coordinator.start("com.example.fixture", workflowSessionId = "save-race-fixture"))
            coordinator.stop(); coordinator.addDraftScroll("down")
            locker = Thread { db.runInTransaction { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) } }.apply { start() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val result = async(Dispatchers.Default) { deps.workflow().execute("solopi://startaction/record?recordMode=stop&sessionId=save-race-fixture") }
            val pending = deps.workflow().javaClass.getDeclaredField("pendingRecordingCase").apply { isAccessible = true }
            withTimeout(5_000) { while (pending.get(deps.workflow()) == null) delay(20) }
            coordinator.addDraftScroll("up")
            release.countDown(); locker.join(10_000)
            val finished = withTimeout(10_000) { result.await() }
            assertTrue(finished.message, finished.success)
            caseId = finished.data.get("caseId").asString
            assertEquals(2, coordinator.state.value.steps.size)
            assertEquals(1, deps.tests().getSteps(requireNotNull(caseId)).size)
        } finally {
            release.countDown(); locker?.join(10_000)
            coordinator.discard()
            caseId?.let { deps.tests().deleteCase(it) }
        }
    }
    @Test fun repeatedSaveAndDatabaseFailureKeepDraftSafe() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableRecordingSave") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val coordinator = deps.recording()
        val db = deps.database()
        val activity = instrumentation.startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as ComponentActivity
        lateinit var viewModel: TestViewModel
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var locker: Thread? = null
        fun makeDraft() {
            check(coordinator.start("com.example.fixture"))
            coordinator.stop()
            coordinator.addDraftScroll("down")
            check(coordinator.state.value.steps.size == 1)
        }
        try {
            instrumentation.runOnMainSync { viewModel = ViewModelProvider(activity)[TestViewModel::class.java] }
            makeDraft()
            locker = Thread {
                db.runInTransaction { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
            }.apply { start() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                viewModel.saveDirectRecording("save-dedup-fixture", "")
                viewModel.saveDirectRecording("save-dedup-fixture", "")
            }
            release.countDown(); locker.join(10_000)
            withTimeout(10_000) { while (coordinator.state.value.hasDraft) delay(50) }
            assertEquals(1, deps.tests().findCasesByName("save-dedup-fixture").size)
            deps.tests().findCasesByName("save-dedup-fixture").forEach { deps.tests().deleteCase(it.id) }

            makeDraft()
            val draft = coordinator.state.value
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER recording_save_fixture_fail BEFORE INSERT ON test_cases WHEN NEW.name = 'save-fail-fixture' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
            instrumentation.runOnMainSync { viewModel.saveDirectRecording("save-fail-fixture", "") }
            withTimeout(10_000) {
                while ((viewModel.toast.value as? UiMessage.Resource)?.resId != R.string.test_case_record_save_failed) delay(50)
            }
            assertEquals(draft, coordinator.state.value)
            assertTrue(deps.tests().findCasesByName("save-fail-fixture").isEmpty())
        } finally {
            release.countDown(); locker?.join(10_000)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS recording_save_fixture_fail")
            coordinator.discard()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
