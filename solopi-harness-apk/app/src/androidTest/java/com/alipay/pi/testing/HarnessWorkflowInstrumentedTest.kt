package com.alipay.pi.testing

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class HarnessWorkflowInstrumentedTest {
    @Test fun batchExportRejectsMissingSelectedCase() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "case-export-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val id = tests.saveCase("export fixture", "", listOf(com.alipay.pi.data.model.TestStep(toolName = "phone_press_back")))
            assertEquals(1, com.google.gson.JsonParser.parseString(tests.exportCases(listOf(id))).asJsonArray.size())
            assertEquals(1, com.google.gson.JsonParser.parseString(tests.exportCasesWithDiagnostics(listOf(id), LegacySoloPiCrypto.DEFAULT_SEED).json).asJsonArray.size())
            val missing = UUID.randomUUID().toString()
            assertTrue(runCatching { tests.exportCases(listOf(id, missing)) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { tests.exportCasesWithDiagnostics(listOf(id, missing), LegacySoloPiCrypto.DEFAULT_SEED) }.exceptionOrNull() is IllegalArgumentException)
        } finally { db.close(); root.deleteRecursively() }
    }
    @Test fun earlierEncryptedInputConversionsRemainExportable() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "harness-input-export-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val fixtureSeed = "legacy-test-fixture"
            val fixtureCipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
                init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(LegacySoloPiCrypto.deriveKey(fixtureSeed), "AES"))
            }
            val ciphertext = fixtureCipher.doFinal("hello".toByteArray()).joinToString("") { "%02X".format(it) }
            for (action in listOf("INPUT_GLOBAL", "INPUT")) {
                val node = if (action == "INPUT") ",\"operationNode\":{\"nodeType\":\"CaptureTree\",\"extra\":{\"captureImage\":\"dGVtcGxhdGU=\",\"originSize\":\"720,1280\"}}" else ""
                val log = """{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"$action","encrypt":true,"operationParam":{"text":"$ciphertext"}}$node}]}"""
                val source = com.google.gson.JsonObject().apply { addProperty("caseName", action); addProperty("operationLog", log) }
                val id = tests.importCasesDetailed(source.toString(), fixtureSeed).caseIds.single()
                val original = requireNotNull(db.testCaseDao().getById(id))
                assertTrue(com.google.gson.JsonParser.parseString(tests.exportCase(id, fixtureSeed)).asJsonObject.has("legacySource"))
                val oldSteps = tests.decodeSteps(original.stepsJson).map { step -> step.copy(arguments = step.arguments - "legacy_global_input" - "legacy_required_input_text") }
                val old = original.copy(stepsJson = Gson().toJson(oldSteps))
                db.testCaseDao().upsert(old.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(old)))
                val exported = requireNotNull(tests.exportCase(id, fixtureSeed))
                assertTrue(com.google.gson.JsonParser.parseString(exported).asJsonObject.has("legacySource"))
                val imported = tests.importCasesDetailed(exported, fixtureSeed)
                assertTrue(imported.error, imported.isSuccess)
                assertEquals(Gson().toJsonTree(tests.decodeSteps(original.stepsJson)), Gson().toJsonTree(tests.decodeSteps(requireNotNull(tests.getCase(imported.caseIds.single())).stepsJson)))
                assertEquals(Gson().toJsonTree(oldSteps), Gson().toJsonTree(tests.decodeSteps(requireNotNull(tests.getCase(id)).stepsJson)))
            }
            val mixed = """{"caseName":"mixed","operationLog":{"steps":[{"stepId":"global","operationMethod":{"actionEnum":"INPUT_GLOBAL","encrypt":true,"operationParam":{"text":"$ciphertext"}}},{"stepId":"search","operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":true,"operationParam":{"text":"$ciphertext"}},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}}"""
            val mixedId = tests.importCasesDetailed(mixed, fixtureSeed).caseIds.single()
            val mixedExport = requireNotNull(tests.exportCase(mixedId, fixtureSeed))
            assertTrue(com.google.gson.JsonParser.parseString(mixedExport).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(mixedExport, fixtureSeed).isSuccess)
            val seed = "custom-export-seed"
            val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
                init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(LegacySoloPiCrypto.deriveKey(seed), "AES"))
            }
            val encrypted = cipher.doFinal("hello".toByteArray()).joinToString("") { "%02X".format(it.toInt() and 0xff) }
            val customLog = """{"steps":[{"stepId":"custom","operationMethod":{"actionEnum":"INPUT_GLOBAL","encrypt":true,"operationParam":{"text":"$encrypted"}}}]}"""
            val custom = com.google.gson.JsonObject().apply { addProperty("caseName", "custom"); addProperty("operationLog", customLog) }
            val customId = tests.importCasesDetailed(custom.toString(), seed).caseIds.single()
            val customEntity = requireNotNull(db.testCaseDao().getById(customId))
            val customOld = customEntity.copy(stepsJson = Gson().toJson(tests.decodeSteps(customEntity.stepsJson).map {
                it.copy(arguments = it.arguments - "legacy_global_input")
            }))
            db.testCaseDao().upsert(customOld.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(customOld)))
            assertFalse(com.google.gson.JsonParser.parseString(tests.exportCase(customId, "wrong-key")).asJsonObject.has("legacySource"))
            assertEquals(1, tests.exportCasesWithDiagnostics(listOf(customId), "wrong-key").omittedLegacySnapshots)
            assertEquals(0, tests.exportCasesWithDiagnostics(listOf(customId), seed).omittedLegacySnapshots)
            val customExport = requireNotNull(tests.exportCase(customId, seed))
            assertTrue(com.google.gson.JsonParser.parseString(customExport).asJsonObject.has("legacySource"))
            assertFalse(customExport.contains(seed))
            assertTrue(tests.importCasesDetailed(customExport, seed).isSuccess)
        } finally { db.close(); root.deleteRecursively() }
    }
    @Test fun duplicateLegacyStepIdsRoundTripOnlyWithExactOrderedSteps() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "harness-duplicate-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val log = """{"steps":[{"stepId":"same","operationMethod":{"actionEnum":"BACK","encrypt":false}},{"stepId":"same","operationMethod":{"actionEnum":"HOME","encrypt":false}},{"operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
            val source = com.google.gson.JsonObject().apply { addProperty("caseName", "duplicate step ids"); addProperty("operationLog", log) }
            val id = tests.importCases(source.toString()).single()
            val exported = com.google.gson.JsonParser.parseString(tests.exportCase(id)).asJsonObject
            assertTrue(exported.has("legacySource"))
            val roundTrip = tests.importCasesDetailed(exported.toString())
            assertTrue(roundTrip.error, roundTrip.isSuccess)
            assertEquals(log, requireNotNull(tests.getCase(roundTrip.caseIds.single())).legacyOperationLog)
            val changed = exported.deepCopy().apply { getAsJsonArray("steps")[1].asJsonObject.addProperty("toolName", "phone_back") }
            val reordered = exported.deepCopy().apply {
                val steps = getAsJsonArray("steps")
                val first = steps[0].deepCopy(); val second = steps[1].deepCopy()
                steps.set(0, second); steps.set(1, first)
            }
            val before = tests.countCases()
            assertFalse(tests.importCasesDetailed("[$exported,$changed]").isSuccess)
            assertFalse(tests.importCasesDetailed(reordered.toString()).isSuccess)
            assertEquals(before, tests.countCases())
        } finally { db.close(); root.deleteRecursively() }
    }
    @Test fun oldScreenshotBarcodeAndSearchExportsRemainImportable() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "harness-old-export-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val fixtures = listOf(
                Triple("SCREENSHOT", """{"text":"fixture"}""", "legacy_screenshot_name"),
                Triple("GENERATE_QR_CODE", """{"scheme":"fixture"}""", "legacy_publish_gallery"),
                Triple("INPUT_SEARCH", """{"text":"fixture"}""", "legacy_editor_text")
            )
            for ((action, params, missing) in fixtures) {
                val node = if (action == "INPUT_SEARCH") ",\"operationNode\":{\"nodeType\":\"AccessibilityNodeTree\",\"resourceId\":\"search\"}" else ""
                val log = """{"steps":[{"stepId":"one","operationMethod":{"actionEnum":"$action","encrypt":false,"operationParam":$params}$node}]}"""
                val source = com.google.gson.JsonObject().apply {
                    addProperty("caseName", "old $action"); addProperty("targetAppPackage", "com.example.target")
                    addProperty("operationLog", log)
                }
                val id = tests.importCases(source.toString()).single()
                assertTrue(com.google.gson.JsonParser.parseString(tests.exportCase(id)).asJsonObject.has("legacySource"))
                val current = requireNotNull(db.testCaseDao().getById(id))
                val oldSteps = tests.decodeSteps(current.stepsJson).map { step ->
                    if (step.arguments.containsKey(missing)) step.copy(arguments = step.arguments - missing) else step
                }
                assertTrue(oldSteps != tests.decodeSteps(current.stepsJson))
                val old = current.copy(stepsJson = Gson().toJson(oldSteps))
                db.testCaseDao().upsert(old.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(old)))
                val exported = requireNotNull(tests.exportCase(id))
                assertFalse(com.google.gson.JsonParser.parseString(exported).asJsonObject.has("legacySource"))
                val imported = tests.importCasesDetailed(exported)
                assertTrue(imported.error, imported.isSuccess)
                assertEquals(oldSteps, tests.decodeSteps(requireNotNull(tests.getCase(imported.caseIds.single())).stepsJson))
            }
            val nodeLog = """{"steps":[{"stepId":"node","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"fixture"}}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "old node mode"); addProperty("operationLog", nodeLog)
            }
            val nodeId = tests.importCases(source.toString()).single()
            val current = requireNotNull(db.testCaseDao().getById(nodeId))
            val oldSteps = tests.decodeSteps(current.stepsJson).map { it.copy(arguments = it.arguments - "legacy_node_mode" - "legacy_node_missing") }
            val old = current.copy(stepsJson = Gson().toJson(oldSteps))
            db.testCaseDao().upsert(old.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(old)))
            val exported = requireNotNull(tests.exportCase(nodeId))
            assertFalse(com.google.gson.JsonParser.parseString(exported).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(exported).isSuccess)
        } finally { db.close(); root.deleteRecursively() }
    }

    @Test fun legacyDetailsReturnOriginalLogOnlyWhileCaseIsUnchanged() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "harness-legacy-log-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val harness = HarnessWorkflowCoordinator(app, tests, app.soloPiSettingsRepository, app.adbManager, TestOperationGate(),
                HarnessAdbConnectCoordinator(app.adbManager, app.soloPiSettingsRepository))
            val log = """{"steps":[{"stepId":"one","operationMethod":{"actionEnum":"BACK","encrypt":false,"operationParam":{}}}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "legacy fixture"); addProperty("targetAppPackage", "com.example.target")
                addProperty("targetAppLabel", "Example"); addProperty("recordMode", "ide_record")
                add("advanceSettings", com.google.gson.JsonParser.parseString("""{"params":[]}""")); addProperty("priority", 1)
                addProperty("operationLog", log)
            }
            val id = tests.importCases(source.toString()).single()
            fun query() = mapOf("type" to "case", "caseName" to "legacy fixture", "caseId" to id)
            val imported = harness.execute(query(), false).data.getAsJsonObject("case")
            assertTrue(imported.get("sourceOperationLogCompatible").asBoolean)
            assertTrue(imported.get("sourceMetadataCompatible").asBoolean)
            assertEquals("Example", imported.get("targetAppLabel").asString)
            assertEquals("ide_record", imported.get("recordMode").asString)
            assertEquals(1, imported.get("priority").asInt)
            assertEquals(com.google.gson.JsonParser.parseString("""{"params":[]}"""),
                com.google.gson.JsonParser.parseString(imported.get("advanceSettings").asString))
            assertEquals(log, imported.get("operationLog").asString)
            assertEquals("solopi-operation-log", imported.get("operationLogFormat").asString)
            val exported = requireNotNull(tests.exportCase(id))
            assertTrue(com.google.gson.JsonParser.parseString(exported).asJsonObject.has("legacySource"))
            val reimportedId = tests.importCases(exported).single()
            val reimported = harness.execute(mapOf("type" to "case", "caseName" to "legacy fixture", "caseId" to reimportedId), false)
                .data.getAsJsonObject("case")
            assertEquals(log, reimported.get("operationLog").asString)
            assertTrue(reimported.get("sourceMetadataCompatible").asBoolean)
            val initialModeSource = source.deepCopy().apply {
                addProperty("caseName", "legacy initial mode")
                add("advanceSettings", com.google.gson.JsonParser.parseString("""{"descriptorMode":"captureMode"}"""))
            }
            val initialModeId = tests.importCases(initialModeSource.toString()).single()
            val initialExport = requireNotNull(tests.exportCase(initialModeId))
            assertTrue(com.google.gson.JsonParser.parseString(initialExport).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(initialExport).isSuccess)
            val previousDocument = com.google.gson.JsonParser.parseString(initialExport).asJsonObject.apply {
                getAsJsonArray("steps").remove(0)
                getAsJsonArray("steps")[0].asJsonObject.getAsJsonObject("arguments")
                    .addProperty("legacy_initial_mode", "captureMode")
            }
            val priorImport = tests.importCasesDetailed(previousDocument.toString())
            assertTrue(priorImport.error, priorImport.isSuccess)
            val priorCase = requireNotNull(tests.getCase(priorImport.caseIds.single()))
            val restoredMode = LegacyActionReplayUpgrade.apply(priorCase, tests.decodeSteps(priorCase.stepsJson))
            assertEquals(ReplayControlFlow.CHANGE_MODE, restoredMode.first().toolName)
            assertEquals("captureMode", restoredMode.first().arguments["mode"])
            val badMode = previousDocument.deepCopy().apply {
                getAsJsonArray("steps")[0].asJsonObject.getAsJsonObject("arguments")
                    .addProperty("legacy_initial_mode", "accessibilityMode")
            }
            assertFalse(tests.importCasesDetailed(badMode.toString()).isSuccess)
            val altered = com.google.gson.JsonParser.parseString(exported).asJsonObject.apply {
                getAsJsonArray("steps")[0].asJsonObject.addProperty("toolName", "phone_home")
            }
            val countBefore = tests.countCases()
            assertFalse(tests.importCasesDetailed("[" + exported + "," + altered + "]").isSuccess)
            assertEquals(countBefore, tests.countCases())
            val withoutStepId = source.deepCopy().apply {
                addProperty("caseName", "legacy no step id")
                addProperty("operationLog", log.replace("\"stepId\":\"one\",", ""))
            }
            val generatedId = tests.importCases(withoutStepId.toString()).single()
            val generatedExport = requireNotNull(tests.exportCase(generatedId))
            assertTrue(com.google.gson.JsonParser.parseString(generatedExport).asJsonObject.has("legacySource"))
            val generatedRoundTrip = tests.importCasesDetailed(generatedExport)
            assertTrue(generatedRoundTrip.error, generatedRoundTrip.isSuccess)
            assertEquals(withoutStepId.get("operationLog").asString, requireNotNull(tests.getCase(generatedRoundTrip.caseIds.single())).legacyOperationLog)
            val multiLog = """{"steps":[{"operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"query"}},"operationNode":{"nodeType":"AccessibilityNodeTree","resourceId":"search"}}]}"""
            val multiSource = source.deepCopy().apply { addProperty("caseName", "generated group"); addProperty("operationLog", multiLog) }
            val multiId = tests.importCases(multiSource.toString()).single()
            val multiExport = requireNotNull(tests.exportCase(multiId))
            val multiDocument = com.google.gson.JsonParser.parseString(multiExport).asJsonObject
            assertEquals(4, multiDocument.getAsJsonArray("steps").size())
            val multiRoundTrip = tests.importCasesDetailed(multiExport)
            assertTrue(multiRoundTrip.error, multiRoundTrip.isSuccess)
            assertEquals(multiLog, requireNotNull(tests.getCase(multiRoundTrip.caseIds.single())).legacyOperationLog)
            val mismatchedGroup = multiDocument.deepCopy().apply {
                getAsJsonArray("steps")[1].asJsonObject.addProperty("id", "${UUID.randomUUID()}-input")
            }
            val changedInput = multiDocument.deepCopy().apply {
                getAsJsonArray("steps")[1].asJsonObject.getAsJsonObject("arguments").addProperty("text", "changed")
            }
            val invalidStepId = multiDocument.deepCopy().apply {
                getAsJsonArray("steps")[0].asJsonObject.addProperty("id", "not-a-uuid-focus")
            }
            val beforeBadGroup = tests.countCases()
            assertFalse(tests.importCasesDetailed("[$multiExport,$mismatchedGroup]").isSuccess)
            assertFalse(tests.importCasesDetailed(changedInput.toString()).isSuccess)
            assertFalse(tests.importCasesDetailed(invalidStepId.toString()).isSuccess)
            assertEquals(beforeBadGroup, tests.countCases())
            val alertSource = source.deepCopy().apply {
                addProperty("caseName", "old alert conversion")
                addProperty("operationLog", """{"steps":[{"stepId":"alert","operationMethod":{"actionEnum":"HANDLE_ALERT","encrypt":false}}]}""")
            }
            val alertId = tests.importCases(alertSource.toString()).single()
            assertTrue(com.google.gson.JsonParser.parseString(tests.exportCase(alertId)).asJsonObject.has("legacySource"))
            val oldAlert = requireNotNull(db.testCaseDao().getById(alertId)).copy(stepsJson = Gson().toJson(listOf(
                com.alipay.pi.data.model.TestStep(id = "alert", toolName = "phone_handle_alert", arguments = mapOf("action" to "confirm"))
            )))
            db.testCaseDao().upsert(oldAlert.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(oldAlert)))
            val oldAlertExport = requireNotNull(tests.exportCase(alertId))
            assertFalse(com.google.gson.JsonParser.parseString(oldAlertExport).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(oldAlertExport).isSuccess)
            val permissionSource = source.deepCopy().apply {
                addProperty("caseName", "old permission conversion")
                addProperty("operationLog", """{"steps":[{"stepId":"permission","operationMethod":{"actionEnum":"HANDLE_PERMISSION_ALERT","encrypt":false}}]}""")
            }
            val permissionId = tests.importCases(permissionSource.toString()).single()
            assertTrue(com.google.gson.JsonParser.parseString(tests.exportCase(permissionId)).asJsonObject.has("legacySource"))
            val oldPermission = requireNotNull(db.testCaseDao().getById(permissionId)).copy(stepsJson = Gson().toJson(listOf(
                com.alipay.pi.data.model.TestStep(id = "permission", toolName = "phone_handle_alert", arguments = mapOf("action" to "allow"))
            )))
            db.testCaseDao().upsert(oldPermission.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(oldPermission)))
            val permissionExport = requireNotNull(tests.exportCase(permissionId))
            assertFalse(com.google.gson.JsonParser.parseString(permissionExport).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(permissionExport).isSuccess)
            val keyboardSource = source.deepCopy().apply {
                addProperty("caseName", "old keyboard conversion")
                addProperty("operationLog", """{"steps":[{"stepId":"key","operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false,"operationParam":{"text":"a1"}}}]}""")
            }
            val keyboardId = tests.importCases(keyboardSource.toString()).single()
            assertTrue(com.google.gson.JsonParser.parseString(tests.exportCase(keyboardId)).asJsonObject.has("legacySource"))
            val oldKeyboard = requireNotNull(db.testCaseDao().getById(keyboardId)).copy(stepsJson = Gson().toJson(listOf(
                com.alipay.pi.data.model.TestStep(id = "key", toolName = "phone_input_text", arguments = mapOf("text" to "a1"))
            )))
            db.testCaseDao().upsert(oldKeyboard.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(oldKeyboard)))
            val oldKeyboardExport = requireNotNull(tests.exportCase(keyboardId))
            assertFalse(com.google.gson.JsonParser.parseString(oldKeyboardExport).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(oldKeyboardExport).isSuccess)
            val clickLog = """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false,"operationParam":{"localClickPos":"0.2,0.75"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":" Save "}}]}"""
            val clickSource = source.deepCopy().apply { addProperty("caseName", "legacy click"); addProperty("operationLog", clickLog) }
            val clickId = tests.importCases(clickSource.toString()).single()
            val clickRoundTrip = tests.importCasesDetailed(requireNotNull(tests.exportCase(clickId)))
            assertTrue(clickRoundTrip.error, clickRoundTrip.isSuccess)
            assertEquals(clickLog, requireNotNull(tests.getCase(clickRoundTrip.caseIds.single())).legacyOperationLog)
            val emptyIdSource = source.deepCopy().apply {
                addProperty("caseName", "old empty id conversion")
                addProperty("operationLog", """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same","resourceId":""}}]}""")
            }
            val emptyIdCase = tests.importCases(emptyIdSource.toString()).single()
            assertTrue(com.google.gson.JsonParser.parseString(tests.exportCase(emptyIdCase)).asJsonObject.has("legacySource"))
            val emptyIdOriginal = requireNotNull(db.testCaseDao().getById(emptyIdCase))
            val previousSteps = tests.decodeSteps(emptyIdOriginal.stepsJson).map { it.copy(arguments = it.arguments - "resource_id") }
            val previousCase = emptyIdOriginal.copy(stepsJson = Gson().toJson(previousSteps))
            db.testCaseDao().upsert(previousCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(previousCase)))
            val previousExport = requireNotNull(tests.exportCase(emptyIdCase))
            assertFalse(com.google.gson.JsonParser.parseString(previousExport).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(previousExport).isSuccess)
            val emptyDescSource = source.deepCopy().apply {
                addProperty("caseName", "old empty description conversion")
                addProperty("operationLog", """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same","description":""}}]}""")
            }
            val emptyDescCase = tests.importCases(emptyDescSource.toString()).single()
            assertTrue(com.google.gson.JsonParser.parseString(tests.exportCase(emptyDescCase)).asJsonObject.has("legacySource"))
            val emptyDescOriginal = requireNotNull(db.testCaseDao().getById(emptyDescCase))
            val oldDescSteps = tests.decodeSteps(emptyDescOriginal.stepsJson).map { it.copy(arguments = it.arguments - "desc") }
            val oldDescCase = emptyDescOriginal.copy(stepsJson = Gson().toJson(oldDescSteps))
            db.testCaseDao().upsert(oldDescCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(oldDescCase)))
            val oldDescExport = requireNotNull(tests.exportCase(emptyDescCase))
            assertFalse(com.google.gson.JsonParser.parseString(oldDescExport).asJsonObject.has("legacySource"))
            assertTrue(tests.importCasesDetailed(oldDescExport).isSuccess)
            tests.updateCase(id, intent = "changed")
            val edited = harness.execute(query(), false).data.getAsJsonObject("case")
            assertFalse(edited.get("sourceOperationLogCompatible").asBoolean)
            assertFalse(edited.has("operationLog"))
            assertFalse(edited.get("sourceMetadataCompatible").asBoolean)
            assertFalse(edited.has("recordMode"))
            assertFalse(com.google.gson.JsonParser.parseString(tests.exportCase(id)).asJsonObject.has("legacySource"))
            assertEquals("solopi-ai-test-steps", edited.get("operationLogFormat").asString)
            val objectSource = source.deepCopy().apply {
                addProperty("caseName", "legacy object")
                add("operationLog", com.google.gson.JsonParser.parseString(log))
            }
            val objectId = tests.importCases(objectSource.toString()).single()
            val objectCase = harness.execute(mapOf("type" to "case", "caseName" to "legacy object", "caseId" to objectId), false)
                .data.getAsJsonObject("case")
            assertEquals(com.google.gson.JsonParser.parseString(log), com.google.gson.JsonParser.parseString(objectCase.get("operationLog").asString))
            val old = TestCaseEntity(id = "legacy-old", name = "legacy-old", intent = "", stepsJson = "[]")
            db.testCaseDao().upsert(old.copy(legacyOperationLog = log, legacySnapshotFingerprint = ReplayCaseFingerprint.of(old)))
            val oldCase = harness.execute(mapOf("type" to "case", "caseName" to "legacy-old"), false).data.getAsJsonObject("case")
            assertTrue(oldCase.get("sourceOperationLogCompatible").asBoolean)
            assertFalse(oldCase.get("sourceMetadataCompatible").asBoolean)
            val invalid = source.deepCopy().apply { addProperty("caseName", "legacy invalid priority"); addProperty("priority", 9) }
            val invalidId = tests.importCases(invalid.toString()).single()
            val invalidCase = harness.execute(mapOf("type" to "case", "caseName" to "legacy invalid priority", "caseId" to invalidId), false)
                .data.getAsJsonObject("case")
            assertTrue(invalidCase.get("sourceOperationLogCompatible").asBoolean)
            assertFalse(invalidCase.get("sourceMetadataCompatible").asBoolean)
            val oversized = TestCaseEntity(id = "legacy-large", name = "legacy-large", intent = "", stepsJson = "[]")
            db.testCaseDao().upsert(oversized.copy(legacyOperationLog = "\"".repeat(70_000),
                legacySnapshotFingerprint = ReplayCaseFingerprint.of(oversized)))
            val tooLarge = harness.execute(mapOf("type" to "case", "caseName" to "legacy-large"), false)
            assertEquals("case_too_large", tooLarge.errorCode)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
    @Test fun legacySnapshotRoundTripRequiresMatchingAesSeed() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "harness-legacy-seed-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val seed = "fixture-custom-seed"
            val cipher = javax.crypto.Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(LegacySoloPiCrypto.deriveKey(seed), "AES"))
            val encrypted = cipher.doFinal("700".toByteArray()).joinToString("") { "%02X".format(it.toInt() and 255) }
            val log = """{"steps":[{"operationMethod":{"actionEnum":"SLEEP","encrypt":true,"operationParam":{"text":"$encrypted"}}}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "encrypted fixture"); addProperty("targetAppPackage", "com.example.target"); addProperty("operationLog", log)
            }
            val imported = tests.importCasesDetailed(source.toString(), seed)
            assertTrue(imported.error, imported.isSuccess)
            assertEquals(1, tests.exportCasesWithDiagnostics(imported.caseIds, "wrong-seed").omittedLegacySnapshots)
            assertEquals(0, tests.exportCasesWithDiagnostics(imported.caseIds, seed).omittedLegacySnapshots)
            val exported = requireNotNull(tests.exportCase(imported.caseIds.single()))
            val roundTrip = tests.importCasesDetailed(exported, seed)
            assertTrue(roundTrip.error, roundTrip.isSuccess)
            val restored = requireNotNull(tests.getCase(roundTrip.caseIds.single()))
            assertEquals(log, restored.legacyOperationLog)
            assertFalse(tests.importCasesDetailed(exported, "wrong-seed").isSuccess)
        } finally { db.close(); root.deleteRecursively() }
    }
    @Test fun boundedCasesAmbiguityAndProtectedOperations() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "harness-fixture-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val gate = TestOperationGate()
            val harness = HarnessWorkflowCoordinator(app, tests, app.soloPiSettingsRepository, app.adbManager, gate,
                HarnessAdbConnectCoordinator(app.adbManager, app.soloPiSettingsRepository))
            db.testCaseDao().upsert(TestCaseEntity(id = "one", name = "duplicate", intent = "one", updatedAt = 20, stepsJson = "[]"))
            db.testCaseDao().upsert(TestCaseEntity(id = "two", name = "duplicate", intent = "two", updatedAt = 10, stepsJson = "[]"))
            db.testCaseDao().upsert(TestCaseEntity(id = "large", name = "large", intent = "large", stepsJson = "[\"${"x".repeat(131_073)}\"]"))
            val cases = harness.execute(mapOf("type" to "cases", "limit" to "1"), false)
            assertEquals(3, cases.data.get("count").asInt)
            assertEquals(1, cases.data.getAsJsonArray("cases").size())
            assertTrue(cases.data.get("truncated").asBoolean)
            assertEquals("invalid_limit", harness.execute(mapOf("type" to "cases", "limit" to "501"), false).errorCode)
            assertEquals("ambiguous_case", harness.execute(mapOf("type" to "case", "caseName" to "duplicate"), false).errorCode)
            val detail = harness.execute(mapOf("type" to "case", "caseName" to "duplicate", "caseId" to "one"), false)
            assertEquals("one", detail.data.getAsJsonObject("case").get("id").asString)
            assertEquals(ReplayCaseFingerprint.of(tests.getCase("one")!!), detail.data.getAsJsonObject("case").get("caseFingerprint").asString)
            assertFalse(detail.data.getAsJsonObject("case").get("sourceOperationLogCompatible").asBoolean)
            assertEquals("case_too_large", harness.execute(mapOf("type" to "case", "caseName" to "large"), false).errorCode)
            assertEquals("adb_required", harness.execute(mapOf("type" to "adb-connect"), false).errorCode)
            assertEquals("missing_request_id", harness.execute(mapOf("type" to "adb-connect"), true).errorCode)
            assertEquals("adb_connect_receipt_not_found", harness.execute(mapOf("type" to "adb-connect-status", "requestId" to "missing"), false).errorCode)
            assertEquals(3, tests.countCases())
            val capabilities = harness.execute(mapOf("type" to "capabilities"), false).data
            assertTrue(capabilities.get("partial").asBoolean)
            assertTrue(capabilities.getAsJsonArray("commands").any { it.asString == "cancel" })
            assertTrue(capabilities.getAsJsonArray("commands").any { it.asString == "screen-record" })
            assertFalse(capabilities.getAsJsonArray("commands").any { it.asString == "plugin" })
            assertEquals(listOf("listItems", "status", "current"), capabilities.getAsJsonArray("performanceQueries").map { it.asString })
            assertEquals(listOf("start", "stop"), capabilities.getAsJsonArray("screenRecordCommands").map { it.asString })
            assertEquals(listOf("start", "cancel"), capabilities.getAsJsonArray("scanCommands").map { it.asString })
            assertTrue(capabilities.getAsJsonArray("historyQueries").any { it.asString == "getPerformance" })
            assertEquals("1.0", capabilities.get("agentProtocolVersion").asString)
            assertTrue(capabilities.get("agentPartial").asBoolean)
            assertTrue(capabilities.getAsJsonArray("agentQueries").any { it.asString == "timeline" })
            assertTrue(capabilities.getAsJsonArray("agentCommands").any { it.asString == "cleanup" })
            assertFalse(capabilities.getAsJsonArray("agentCommands").any { it.asString == "fixture-reply-send" })
            assertFalse(capabilities.getAsJsonArray("transports").any { it.asString == "adb-forward-http" })
            assertEquals("idle", harness.execute(mapOf("type" to "result"), false).data.get("state").asString)
            val health = harness.execute(mapOf("type" to "health"), false).data
            assertEquals("idle", health.getAsJsonObject("run").get("state").asString)
            assertEquals(listOf("powerSave"), health.getAsJsonObject("executionProfiles").getAsJsonObject("host")
                .getAsJsonArray("advisoryPermissions").map { it.asString })
            val identity = HarnessReplayIdentity("run-owned", "duplicate", "request-owned")
            assertTrue(gate.tryStartExecution(identity))
            val running = harness.execute(mapOf("type" to "health"), false).data.getAsJsonObject("run")
            assertEquals("running", running.get("state").asString)
            assertEquals(identity.runId, running.get("runId").asString)
            assertEquals("adb_required", harness.execute(mapOf("type" to "cancel", "runId" to identity.runId), false).errorCode)
            assertEquals("run_id_mismatch", harness.execute(mapOf("type" to "cancel", "runId" to "other"), true).errorCode)
            val accepted = harness.execute(mapOf("type" to "cancel", "runId" to identity.runId), true)
            assertTrue(accepted.data.get("accepted").asBoolean)
            assertEquals("cancel_requested", accepted.data.getAsJsonObject("run").get("state").asString)
            assertEquals("no_active_run", harness.execute(mapOf("type" to "cancel", "runId" to identity.runId), true).errorCode)
            gate.finishExecution(HarnessReplayOutcome(status = "aborted", wasCancelled = true))
            assertEquals("cancelled", harness.execute(mapOf("type" to "status"), false).data.get("state").asString)
            assertEquals("cancelled", harness.execute(mapOf("type" to "health"), false).data.getAsJsonObject("run").get("state").asString)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun deletionIsProtectedIdempotentAndKeepsHistory() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = File(app.cacheDir, "harness-delete-fixture-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val gate = TestOperationGate()
            val harness = HarnessWorkflowCoordinator(app, tests, app.soloPiSettingsRepository, app.adbManager, gate,
                HarnessAdbConnectCoordinator(app.adbManager, app.soloPiSettingsRepository))
            val one = TestCaseEntity(id = "one", name = "duplicate", intent = "one")
            val two = TestCaseEntity(id = "two", name = "duplicate", intent = "two")
            db.testCaseDao().upsert(one)
            db.testCaseDao().upsert(two)
            db.testReportDao().upsert(TestReportEntity(id = "report-one", caseId = one.id, caseName = one.name, status = "passed"))
            val params = mapOf("type" to "case-delete", "requestId" to "request-one", "caseName" to one.name, "confirmCaseName" to one.name)
            assertEquals("adb_required", harness.execute(params, false).errorCode)
            assertEquals("confirmation_mismatch", harness.execute(params + ("confirmCaseName" to "other"), true).errorCode)
            val ambiguous = params + ("requestId" to "request-ambiguous")
            assertEquals("ambiguous_case", harness.execute(ambiguous, true).errorCode)
            assertEquals("ambiguous_case", harness.execute(mapOf("type" to "case-delete-status", "requestId" to "request-ambiguous"), false).errorCode)
            assertEquals("ambiguous_case", harness.execute(ambiguous, true).errorCode)
            assertEquals("request_id_conflict", harness.execute(ambiguous + ("caseId" to one.id), true).errorCode)
            assertTrue(gate.tryStartExecution())
            assertEquals("case_active", harness.execute(params + ("caseId" to one.id), true).errorCode)
            gate.finishExecution()
            val chosen = params + ("caseId" to one.id)
            assertTrue(harness.execute(chosen, true).data.get("deleted").asBoolean)
            assertNull(tests.getCase(one.id))
            assertNotNull(db.testReportDao().getById("report-one"))
            assertTrue(harness.execute(chosen, true).data.get("deleted").asBoolean)
            assertEquals("request_id_conflict", harness.execute(params + ("caseId" to two.id), true).errorCode)
            assertTrue(harness.execute(mapOf("type" to "case-delete-status", "requestId" to "request-one"), false).data.get("deleted").asBoolean)
            assertEquals("case_delete_receipt_not_found", harness.execute(mapOf("type" to "case-delete-status", "requestId" to "missing"), false).errorCode)
            val stale = tests.getCase(two.id)!!
            db.testCaseDao().upsert(stale.copy(intent = "changed"))
            assertFalse(tests.deleteCaseIfUnchanged(stale, requireUniqueName = false))
            val changed = tests.getCase(two.id)!!
            db.testCaseDao().upsert(TestCaseEntity(id = "three", name = changed.name, intent = "three"))
            assertFalse(tests.deleteCaseIfUnchanged(changed, requireUniqueName = true))
            assertNotNull(tests.getCase(two.id))
            assertNotNull(tests.getCase("three"))
        } finally { db.close(); root.deleteRecursively() }
    }
}
