package com.alipay.pi.testing

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.DatabaseMigrations
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Opt-in, UUID-scoped replay fixture for an isolated emulator. */
@RunWith(AndroidJUnit4::class)
class HarnessReplayFixtureInstrumentedTest {
    @Test fun fixture(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableHarnessReplay") == "1")
        val id = requireNotNull(args.getString("fixtureId"))
        require(UUID.fromString(id).toString() == id)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "pi_db")
            .addMigrations(DatabaseMigrations.MIGRATION_11_12, DatabaseMigrations.MIGRATION_12_13,
                DatabaseMigrations.MIGRATION_13_14, DatabaseMigrations.MIGRATION_14_15,
                DatabaseMigrations.MIGRATION_15_16, DatabaseMigrations.MIGRATION_16_17,
                DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19,
                DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21,
                DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30).build()
        val repo = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(context.filesDir))
        val caseName = "harness-replay-$id"
        val caseId = "harness-replay-$id"
        val importFile = File(requireNotNull(context.getExternalFilesDir("harness-import")), "harness-replay-$id.json")
        try {
            when (args.getString("stage")) {
                "setup-legacy-search-scroll" -> {
                    check(repo.getCase(caseId) == null)
                    val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
                    require(port in 1024..65535)
                    (context as com.alipay.pi.QwenPawApplication).soloPiSettingsRepository.updateSetting { it.copy(adbServer = "127.0.0.1:$port") }
                    val log = """{"steps":[{"stepId":"prepare","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"10000"}}},{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"Scroll item 15"}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    repo.saveCase(caseName, "Disposable Harness replay test", SoloPiCaseConverter.convert(listOf(source)).cases.single().steps, id = caseId)
                }
                "setup-legacy-node-type", "setup-legacy-node-type-mismatch" -> {
                    check(repo.getCase(caseId) == null)
                    val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
                    require(port in 1024..65535)
                    (context as com.alipay.pi.QwenPawApplication).soloPiSettingsRepository.updateSetting { it.copy(adbServer = "127.0.0.1:$port") }
                    val log = """{"steps":[{"stepId":"prepare","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"5000"}}},{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"className":"android.widget.Button","text":"legacy-node-type-target"}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map { it.copy(arguments = it.arguments - "legacy_accessibility_node") }
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log)
                    val fingerprint = if (args.getString("stage") == "setup-legacy-node-type") ReplayCaseFingerprint.of(stored) else "0".repeat(64)
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = fingerprint))
                }
                "setup-legacy-search-no-retry" -> {
                    check(repo.getCase(caseId) == null)
                    repo.saveCase(caseName, "Disposable Harness replay test", listOf(TestStep(
                        toolName = "phone_press_enter", arguments = mapOf("legacy_editor_text" to "missing-focus"),
                        maxRetries = 2, retryDelayMs = 0)), id = caseId)
                }
                "verify-legacy-search-no-retry" -> {
                    val runId = requireNotNull(args.getString("runIds"))
                    require(UUID.fromString(runId).toString() == runId)
                    val report = repo.getReportsByRun(runId).single()
                    check(report.caseId == caseId)
                    val result = repo.decodeResults(report.stepsResultJson).single()
                    check(result.status == "failed" && result.retryable == false && result.attemptCount == 1)
                }
                "setup-legacy-search" -> {
                    check(repo.getCase(caseId) == null)
                    val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
                    require(port in 1024..65535)
                    (context as com.alipay.pi.QwenPawApplication).soloPiSettingsRepository.updateSetting { it.copy(adbServer = "127.0.0.1:$port") }
                    val log = """{"steps":[{"stepId":"prepare","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"5000"}}},{"stepId":"search","operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"query"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","description":"legacy-unicode-field"}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
                        if (it.toolName == "phone_press_enter") it.copy(arguments = it.arguments - "legacy_editor_text") else it
                    }
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log)
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
                }
                "verify-legacy-search-unchanged" -> {
                    val stored = requireNotNull(repo.getCase(caseId))
                    check(stored.legacySnapshotFingerprint == ReplayCaseFingerprint.of(stored))
                    check(repo.decodeSteps(stored.stepsJson).single { it.toolName == "phone_press_enter" }.arguments.isEmpty())
                }
                "setup-legacy-mode-mismatch", "setup-legacy-mode-restored" -> {
                    check(repo.getCase(caseId) == null)
                    val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
                    require(port in 1024..65535)
                    (context as com.alipay.pi.QwenPawApplication).soloPiSettingsRepository.updateSetting { it.copy(adbServer = "127.0.0.1:$port") }
                    val back = if (args.getString("stage") == "setup-legacy-mode-restored") """,{"stepId":"back","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"accessibilityMode"}}}""" else ""
                    val log = """{"steps":[{"stepId":"mode","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"captureMode"}}}$back,{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-desc-target","description":"named"}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
                        it.copy(arguments = it.arguments - "legacy_node_mode" - "legacy_node_missing")
                    }
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log)
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
                }
                "setup-legacy-empty-desc" -> {
                    check(repo.getCase(caseId) == null)
                    val log = """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-desc-target","description":""}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map { it.copy(arguments = it.arguments - "desc") }
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log)
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
                }
                "setup-legacy-empty-id" -> {
                    check(repo.getCase(caseId) == null)
                    val log = """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-id-target","resourceId":""}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map { it.copy(arguments = it.arguments - "resource_id") }
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log)
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
                }
                "setup-legacy-alert" -> {
                    check(repo.getCase(caseId) == null)
                    val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
                    require(port in 1024..65535)
                    (context as com.alipay.pi.QwenPawApplication).soloPiSettingsRepository.updateSetting { it.copy(adbServer = "127.0.0.1:$port") }
                    val log = """{"steps":[{"operationMethod":{"actionEnum":"HANDLE_ALERT","encrypt":false}},{"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
                        if (it.toolName == "phone_handle_alert") it.copy(arguments = mapOf("action" to "confirm")) else it
                    }
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log)
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
                }
                "setup-legacy-permission" -> {
                    check(repo.getCase(caseId) == null)
                    val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
                    require(port in 1024..65535)
                    (context as com.alipay.pi.QwenPawApplication).soloPiSettingsRepository.updateSetting { it.copy(adbServer = "127.0.0.1:$port") }
                    val log = """{"steps":[{"operationMethod":{"actionEnum":"HANDLE_PERMISSION_ALERT","encrypt":false}},{"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
                        if (it.toolName == "phone_handle_alert") it.copy(arguments = mapOf("action" to "allow")) else it
                    }
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log)
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
                }
                "setup-legacy-keyboard", "setup-legacy-keyboard-multi", "setup-legacy-keyboard-no-metadata" -> {
                    check(repo.getCase(caseId) == null)
                    val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
                    require(port in 1024..65535)
                    (context as com.alipay.pi.QwenPawApplication).soloPiSettingsRepository.updateSetting { it.copy(adbServer = "127.0.0.1:$port") }
                    val multi = args.getString("stage") != "setup-legacy-keyboard"
                    val log = if (multi) """{"steps":[{"operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false,"operationParam":{"text":"a1b"}}},{"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
                        else """{"steps":[{"operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false,"operationParam":{"text":"a1b"}}}]}"""
                    val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("caseDesc", "Disposable Harness replay test"); addProperty("operationLog", log) }
                    val old = if (multi) SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
                        if (it.toolName == "phone_input_text") it.copy(arguments = it.arguments - "legacy_keyboard") else it
                    } else listOf(TestStep(id = "generated-keyboard", toolName = "phone_input_text", arguments = mapOf("text" to "a1b")))
                    repo.saveCase(caseName, "Disposable Harness replay test", old, id = caseId)
                    val stored = requireNotNull(db.testCaseDao().getById(caseId)).copy(legacyOperationLog = log,
                        legacySourceMetadataJson = if (args.getString("stage") == "setup-legacy-keyboard-no-metadata") null else LegacySourceMetadata.fromImport(source)?.toString())
                    db.testCaseDao().upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
                }
                "setup-import" -> {
                    check(importFile.createNewFile())
                    importFile.writeText(Gson().toJson(mapOf("name" to caseName, "intent" to "disposable import fixture",
                        "targetPackage" to "com.android.settings", "steps" to listOf(mapOf("toolName" to "phone_wait",
                            "arguments" to mapOf("seconds" to 0.2))))))
                    println("HARNESS_IMPORT_FILE=${importFile.absolutePath}")
                }
                "verify-import-file" -> check(importFile.isFile)
                "cleanup-stage" -> {
                    val stageId = requireNotNull(args.getString("stageId"))
                    require(UUID.fromString(stageId).toString() == stageId)
                    val staged = File(requireNotNull(context.getExternalFilesDir("harness-import")), "staged-$stageId.json")
                    if (staged.exists()) check(staged.delete())
                }
                "setup", "setup-empty", "setup-delete", "setup-retry", "setup-no-retry", "setup-variable", "setup-limits", "setup-loop", "setup-control-limit", "setup-control-cancel", "setup-open" -> {
                    check(repo.getCase(caseId) == null)
                    val waitSeconds = args.getString("waitSeconds")?.toDoubleOrNull() ?: 30.0
                    require(waitSeconds == 30.0 || waitSeconds == 0.2)
                    val steps = when (args.getString("stage")) {
                        "setup-open" -> listOf(TestStep(toolName = "phone_open_app", arguments = mapOf("package_name" to "com.android.settings")))
                        "setup-empty" -> emptyList()
                        "setup-retry" -> listOf(TestStep(toolName = "fixture_missing_tool", maxRetries = 2, retryDelayMs = 0))
                        "setup-no-retry" -> listOf(TestStep(toolName = "phone_click", arguments = mapOf("x" to 100, "y" to 100),
                            maxRetries = 2, retryDelayMs = 0, recordedDisplay = RecordedDisplay(1080, 1920, 1)))
                        "setup-variable" -> listOf(
                            TestStep(toolName = "solopi_set_variable", arguments = mapOf("name" to "delay", "value" to "0.2")),
                            TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to "\${delay}"))
                        )
                        "setup-limits" -> List(5) { TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 0.0, "fixture" to "a".repeat(15_000))) } +
                            TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 0.0, "fixture" to "b".repeat(20_000))) +
                            TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 0.0, "fixture" to "small"))
                        "setup-loop" -> listOf(
                            TestStep(toolName = "solopi_set_variable", arguments = mapOf("name" to "count", "value" to "0", "type" to "integer")),
                            TestStep(toolName = "solopi_while", arguments = mapOf("expression" to "\${count}<3", "scope" to 2)),
                            TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to "\${count}")),
                            TestStep(toolName = "solopi_set_variable", arguments = mapOf("name" to "count", "value" to "\${count}+1", "type" to "integer"))
                        )
                        "setup-control-limit" -> listOf(TestStep(toolName = "solopi_while", arguments = mapOf("expression" to "loop::300", "scope" to 0, "max_iterations" to 301)))
                        "setup-control-cancel" -> listOf(
                            TestStep(toolName = "solopi_while", arguments = mapOf("expression" to "loop::2", "scope" to 1)),
                            TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 30.0))
                        )
                        else -> listOf(TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to waitSeconds)))
                    }
                    repo.saveCase(caseName, "Disposable Harness replay test", steps, id = caseId)
                    if (args.getString("stage") == "setup-delete") {
                        val reportId = "harness-report-$id"
                        check(db.testReportDao().getById(reportId) == null)
                        db.testReportDao().upsert(TestReportEntity(id = reportId, caseId = caseId, caseName = caseName, status = "passed"))
                    }
                }
                "verify-deleted" -> {
                    check(repo.getCase(caseId) == null)
                    check(db.testReportDao().getById("harness-report-$id")?.caseId == caseId)
                }
                "verify-no-retry" -> {
                    val runId = requireNotNull(args.getString("runIds"))
                    require(UUID.fromString(runId).toString() == runId)
                    val report = repo.getReportsByRun(runId).single()
                    check(report.caseId == caseId)
                    val result = repo.decodeResults(report.stepsResultJson).single()
                    check(result.error?.contains("Display rotation changed") == true)
                    check(result.retryable == false && result.attemptCount == 1)
                }
                "cleanup" -> {
                    val existing = repo.getCase(caseId)
                    check(existing == null || existing.name == caseName)
                    args.getString("runIds").orEmpty().split(',').filter(String::isNotBlank).forEach { runId ->
                        require(UUID.fromString(runId).toString() == runId)
                        val run = repo.getRun(runId)
                        val reports = repo.getReportsByRun(runId)
                        check(run == null || run.name == "Scheme replay: $caseName")
                        check(reports.all { it.caseId == caseId && it.caseName == caseName })
                        repo.deleteRun(runId)
                    }
                    if (existing != null) repo.deleteCase(caseId)
                    val reportId = "harness-report-$id"
                    val report = db.testReportDao().getById(reportId)
                    check(report == null || (report.caseId == caseId && report.caseName == caseName))
                    if (report != null) db.testReportDao().delete(reportId)
                    if (importFile.exists()) check(importFile.delete())
                }
                else -> error("Unknown fixture stage")
            }
        } finally { db.close() }
        Unit
    }
}
