package com.alipay.pi.testing

import android.system.Os
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class HarnessImportInstrumentedTest {
    @Test fun managedImportIsBoundedProtectedAndTransactional() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val root = requireNotNull(app.getExternalFilesDir("harness-import"))
        val id = UUID.randomUUID().toString()
        val input = File(root, "native-$id.json")
        val legacy = File(root, "legacy-$id.json")
        val oversized = File(root, "large-$id.json")
        val outside = File(app.cacheDir, "outside-$id.json")
        val evidence = File(app.cacheDir, "harness-import-fixture-$id")
        val symlink = File(evidence, "link-$id.json")
        val inside = File(evidence, "inside-$id.json")
        val insideLink = File(evidence, "inside-link-$id.json")
        check(evidence.mkdir())
        try {
            listOf(input, legacy, oversized, outside, inside).forEach { check(it.createNewFile()) }
            input.writeText("""{"name":"imported-$id","intent":"fixture","targetPackage":"com.example.target","steps":[{"toolName":"phone_wait","arguments":{"seconds":1}}]}""")
            outside.writeText("{}")
            Os.symlink(outside.path, symlink.path)
            Os.symlink(inside.path, insideLink.path)
            RandomAccessFile(oversized, "rw").use { it.setLength(ManagedHarnessImportReader.MAX_BYTES.toLong() + 1) }
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(evidence))
            val gate = TestOperationGate()
            val harness = HarnessWorkflowCoordinator(app, tests, app.soloPiSettingsRepository, app.adbManager, gate,
                HarnessAdbConnectCoordinator(app.adbManager, app.soloPiSettingsRepository))
            val params = mapOf("type" to "case-import", "requestId" to "request-one", "path" to input.path)
            assertEquals("adb_required", harness.execute(params, false).errorCode)
            val badPath = params + mapOf("requestId" to "request-bad-path", "path" to outside.path)
            assertEquals("invalid_import_path", harness.execute(badPath, true).errorCode)
            assertEquals("invalid_import_path", harness.execute(mapOf("type" to "case-import-status", "requestId" to "request-bad-path"), false).errorCode)
            assertEquals("invalid_import_path", harness.execute(badPath, true).errorCode)
            assertEquals("request_id_conflict", harness.execute(badPath + ("path" to input.path), true).errorCode)
            assertEquals("invalid_import_path", ManagedHarnessImportReader.read(evidence, symlink.path).error)
            assertEquals("invalid_import_path", ManagedHarnessImportReader.read(evidence, insideLink.path).error)
            assertEquals("case_file_too_large", harness.execute(params + mapOf("requestId" to "request-large", "path" to oversized.path), true).errorCode)
            assertTrue(gate.tryStartExecution())
            assertEquals("case_active", harness.execute(params, true).errorCode)
            gate.finishExecution()
            val first = harness.execute(params, true)
            assertTrue(first.message, first.success)
            val oldId = first.data.get("caseId").asString
            assertEquals("solopi-ai", first.data.get("format").asString)
            assertTrue(first.data.get("sourceRetained").asBoolean)
            assertTrue(input.exists())
            assertEquals(oldId, harness.execute(params, true).data.get("caseId").asString)
            assertEquals(1, tests.countCases())
            assertEquals("request_id_conflict", harness.execute(params + ("replace" to "true"), true).errorCode)
            assertEquals("duplicate_case", harness.execute(params + ("requestId" to "request-two"), true).errorCode)
            db.testReportDao().upsert(TestReportEntity(id = "report", caseId = oldId, caseName = "imported-$id", status = "passed"))
            val replaced = harness.execute(params + mapOf("requestId" to "request-replace", "replace" to "true"), true)
            assertTrue(replaced.message, replaced.success)
            assertEquals(1, replaced.data.get("replaced").asInt)
            assertNull(tests.getCase(oldId))
            assertNotNull(db.testReportDao().getById("report"))
            assertEquals(1, tests.countCases())
            assertEquals(oldId, harness.execute(mapOf("type" to "case-import-status", "requestId" to "request-one"), false).data.get("caseId").asString)
            legacy.writeText(Gson().toJson(mapOf("caseName" to "legacy-$id", "caseDesc" to "fixture", "targetAppPackage" to "com.example.target",
                "operationLog" to """{"steps":[{"stepId":"s1","operationMethod":{"actionEnum":"BACK","encrypt":false,"operationParam":{}}}]}""")))
            val converted = harness.execute(params + mapOf("requestId" to "request-legacy", "path" to legacy.path), true)
            assertTrue(converted.message, converted.success)
            assertEquals("solopi-legacy", converted.data.get("format").asString)
            assertEquals(2, tests.countCases())
            input.writeText("""{"name":"broken","targetPackage":"com.example.target","steps":[]}""")
            assertEquals("invalid_case", harness.execute(params + ("requestId" to "request-invalid"), true).errorCode)
            assertEquals(2, tests.countCases())
            input.writeText("[".repeat(65) + "0" + "]".repeat(65))
            assertEquals("invalid_case_json", harness.execute(params + ("requestId" to "request-deep"), true).errorCode)
            legacy.writeText(Gson().toJson(mapOf("caseName" to "deep-$id", "targetAppPackage" to "com.example.target",
                "operationLog" to ("[".repeat(65) + "0" + "]".repeat(65)))))
            assertEquals("invalid_case_json", harness.execute(params + mapOf("requestId" to "request-deep-legacy", "path" to legacy.path), true).errorCode)
            assertEquals(2, tests.countCases())
            db.testCaseDao().upsert(TestCaseEntity(id = "occupied", name = "occupied", intent = "fixture"))
            db.testCaseDao().upsert(TestCaseEntity(id = "victim", name = "victim", intent = "fixture"))
            try {
                db.testCaseDao().insertHarnessCase(TestCaseEntity(id = "occupied", name = "victim", intent = "fixture"), true)
                fail("Primary key collision must roll back replacement")
            } catch (_: android.database.sqlite.SQLiteConstraintException) { }
            assertNotNull(tests.getCase("victim"))
            assertEquals("occupied", tests.getCase("occupied")?.name)
        } finally {
            db.close()
            listOf(input, legacy, oversized, symlink, outside).forEach { if (it.exists() || it == symlink) it.delete() }
            evidence.deleteRecursively()
        }
    }
}
