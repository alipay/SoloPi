package com.alipay.pi.testing

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSampleEntity
import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.data.repository.HistoryArchiveResult
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.Gson
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Isolated Room database and uniquely owned evidence directory; never touches user history. */
@RunWith(AndroidJUnit4::class)
class HistoryWorkflowInstrumentedTest {
    private suspend fun fixture(block: suspend (AppDatabase, HistoryWorkflowCoordinator, TestOperationGate, File) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val root = File(context.cacheDir, "history-fixture-${UUID.randomUUID()}")
        check(root.mkdir())
        try {
            val gson = Gson()
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), gson, EvidenceStorage(root))
            val performance = PerformanceSessionRepository(db.performanceSessionDao(), db.performanceSampleDao(), db.performanceResponseEventDao(), gson, db.performanceResetEventDao())
            val gate = TestOperationGate()
            val fixtureContext = object : ContextWrapper(context) {
                override fun getFilesDir(): File = root
                override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            }
            block(db, HistoryWorkflowCoordinator(tests, performance, gate, gson, fixtureContext), gate, root)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun reportPlanSnapshotIsBoundedAndIndependent() = runBlocking {
        fixture { db, history, _, root ->
            val repository = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), Gson(), EvidenceStorage(root))
            val first = listOf(TestStep(id = "step-a", toolName = "phone_click", arguments = mapOf("text" to "original")))
            repository.saveReport("case-a", "case", "passed", emptyList(), 0, reportId = "plan-a", plannedSteps = first)
            repository.saveReport("case-a", "case", "passed", emptyList(), 0, reportId = "plan-b",
                plannedSteps = listOf(first.single().copy(arguments = mapOf("text" to "changed"))))
            repository.saveReport("case-a", "case", "passed", emptyList(), 0, reportId = "plan-large",
                plannedSteps = listOf(first.single().copy(arguments = mapOf("text" to "x".repeat(300_000)))))
            repository.saveReport("case-a", "case", "passed", emptyList(), 0, reportId = "plan-preview-large",
                plannedSteps = listOf(first.single().copy(arguments = mapOf("text" to "x".repeat(70_000)))))
            repository.saveReport("case-a", "case", "aborted", emptyList(), 0, reportId = "plan-old")
            assertTrue(db.testReportDao().getById("plan-a")!!.plannedStepsJson!!.contains("original"))
            assertTrue(db.testReportDao().getById("plan-b")!!.plannedStepsJson!!.contains("changed"))
            assertNull(db.testReportDao().getById("plan-large")!!.plannedStepsJson)
            assertNull(db.testReportDao().getById("plan-old")!!.plannedStepsJson)
            val records = history.execute(mapOf("action" to "listReplay"), false).data.getAsJsonArray("records")
            val statuses = mutableListOf<String>()
            val contents = mutableListOf<String>()
            for (record in records) {
                val query = mapOf("action" to "getReplay", "id" to record.asJsonObject.get("id").asString)
                val detail = history.execute(query, false)
                assertFalse(detail.data.toString().contains("original"))
                assertFalse(detail.data.toString().contains("changed"))
                val protected = history.execute(query, true).data.getAsJsonArray("reports")[0].asJsonObject
                protected.get("plannedStepsStatus")?.let { statuses += it.asString }
                protected.getAsJsonArray("plannedSteps")?.let { contents += it.toString() }
            }
            assertEquals(2, statuses.count { it == "available" })
            assertEquals(1, statuses.count { it == "content_limit" })
            assertTrue(contents.any { it.contains("original") })
            assertTrue(contents.any { it.contains("changed") })
        }
    }

    @Test fun listDetailAndValidationRespectStorageUnits() = runBlocking {
        fixture { db, history, _, _ ->
            db.testRunDao().upsert(TestRunEntity(id = "run-a", name = "batch", status = "passed", durationMs = 300, createdAt = 2_000))
            db.testReportDao().upsert(TestReportEntity(id = "r1", caseId = "c1", caseName = "first", status = "passed", runId = "run-a",
                controlFlowTraceJson = """{"decisions":[{"stepId":"condition","type":"solopi_if","decision":false}],"truncated":false}""",
                deviceSnapshotJson = """{"apiLevel":30,"model":"fixture-model"}""",
                attemptTraceJson = """{"attempts":[{"stepId":"s1","attempt":1,"status":"cancelled"}],"truncated":false}""",
                stepsResultJson = """[{"stepId":"s1","toolName":"phone_click","status":"passed","durationMs":42,"attemptCount":2,"observed":"sensitive","resolvedStepJson":"{\"toolName\":\"phone_click\",\"arguments\":{\"text\":\"private-fixture\"}}","resolvedStepOmitted":false}]"""))
            db.testReportDao().upsert(TestReportEntity(id = "r2", caseId = "c2", caseName = "second", status = "failed", runId = "run-a"))
            db.testReportDao().upsert(TestReportEntity(id = "legacy", caseId = "c3", caseName = "legacy", status = "passed", createdAt = 1_000))
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "p1", name = "sample", targetPackage = "org.example", sampleIntervalMs = 1000))

            val listed = history.execute(mapOf("action" to "listReplay", "limit" to "1"), false)
            assertTrue(listed.success)
            assertEquals(2, listed.data.get("total").asInt)
            assertEquals(1, listed.data.get("returned").asInt)
            assertTrue(listed.data.get("truncated").asBoolean)
            val entry = listed.data.getAsJsonArray("records")[0].asJsonObject
            assertEquals("run", entry.get("storageUnit").asString)
            assertEquals(1_700L, entry.get("startTime").asLong)
            assertEquals("recorded_at_minus_duration", entry.get("timeSource").asString)
            assertFalse(entry.get("pathAvailable").asBoolean)
            val id = entry.get("id").asString
            assertTrue(id.matches(Regex("replay-[0-9a-f]{64}")))
            val detail = history.execute(mapOf("action" to "getReplay", "id" to id), false)
            assertTrue(detail.success)
            assertEquals(entry.get("startTime").asLong, detail.data.getAsJsonObject("info").get("startTime").asLong)
            assertEquals(2, detail.data.get("reportCount").asInt)
            assertEquals(2, detail.data.getAsJsonArray("reports").size())
            val report = detail.data.getAsJsonArray("reports").map { it.asJsonObject }.first { it.get("caseName").asString == "first" }
            val step = report.getAsJsonArray("steps")[0].asJsonObject
            assertEquals("phone_click", step.get("toolName").asString)
            assertEquals(42L, step.get("durationMs").asLong)
            assertEquals(2, step.get("attemptCount").asInt)
            assertFalse(step.has("resolvedStep"))
            assertTrue(report.get("controlFlowTraceAvailable").asBoolean)
            assertFalse(report.has("controlFlowTrace"))
            assertTrue(report.get("deviceSnapshotAvailable").asBoolean)
            assertFalse(report.has("deviceSnapshot"))
            assertTrue(report.get("attemptTraceAvailable").asBoolean)
            assertFalse(report.has("attemptTrace"))
            val privateDetail = history.execute(mapOf("action" to "getReplay", "id" to id), true).data
            val privateReport = privateDetail.getAsJsonArray("reports").map { it.asJsonObject }.first { it.get("caseName").asString == "first" }
            val resolved = privateReport.getAsJsonArray("steps")[0].asJsonObject.getAsJsonObject("resolvedStep")
            assertFalse(privateReport.getAsJsonObject("controlFlowTrace").getAsJsonArray("decisions")[0].asJsonObject.get("decision").asBoolean)
            assertEquals("fixture-model", privateReport.getAsJsonObject("deviceSnapshot").get("model").asString)
            assertEquals("cancelled", privateReport.getAsJsonObject("attemptTrace").getAsJsonArray("attempts")[0].asJsonObject.get("status").asString)
            assertEquals("private-fixture", resolved.getAsJsonObject("arguments").get("text").asString)
            assertFalse(step.has("observed"))
            assertFalse(detail.data.get("filesAvailable").asBoolean)
            val performance = history.execute(mapOf("action" to "listPerformance"), false)
            assertEquals(1, performance.data.get("total").asInt)
            val performanceId = performance.data.getAsJsonArray("records")[0].asJsonObject.get("id").asString
            assertTrue(history.execute(mapOf("action" to "getPerformance", "id" to performanceId), false).success)
            assertEquals("invalid_limit", history.execute(mapOf("action" to "listReplay", "limit" to "501"), false).errorCode)
            assertEquals("invalid_id", history.execute(mapOf("action" to "getReplay", "id" to "../test"), false).errorCode)
            assertEquals("missing_action", history.execute(emptyMap(), false).errorCode)
        }
    }

    @Test fun replayDeletionRequiresTrustedTransportAndPreservesOtherEvidence() = runBlocking {
        fixture { db, history, gate, root ->
            db.testRunDao().upsert(TestRunEntity(id = "run-a", name = "owned", status = "passed"))
            db.testReportDao().upsert(TestReportEntity(id = "r1", caseId = "c1", caseName = "one", status = "passed", runId = "run-a",
                logcatPath = File(root, "test_screenshots/other/frame.png").absolutePath,
                evidenceManifestPath = File(root, "test_screenshots/other/evidence.json").absolutePath))
            db.testReportDao().upsert(TestReportEntity(id = "r2", caseId = "c2", caseName = "two", status = "passed", runId = "run-a"))
            db.testReportDao().upsert(TestReportEntity(id = "other", caseId = "c3", caseName = "other", status = "passed"))
            val owned = File(root, "test_screenshots/r1/frame.png").apply { parentFile!!.mkdirs(); writeText("owned") }
            val other = File(root, "test_screenshots/other/frame.png").apply { parentFile!!.mkdirs(); writeText("other") }
            val list = history.execute(mapOf("action" to "listReplay"), false).data.getAsJsonArray("records")
            val id = list.map { it.asJsonObject }.first { it.get("storageUnit").asString == "run" }.get("id").asString
            fun params(request: String) = mapOf("action" to "deleteReplay", "id" to id, "confirmId" to id, "requestId" to request)
            assertEquals("mutation_transport_required", history.execute(params("denied"), false).errorCode)
            assertEquals("confirmation_mismatch", history.execute(params("bad") + ("confirmId" to "other"), true).errorCode)
            assertTrue(owned.exists())
            assertTrue(gate.tryStartExecution())
            try { assertEquals("replay_active", history.execute(params("active"), true).errorCode) }
            finally { gate.finishExecution() }
            assertNotNull(db.testRunDao().getById("run-a"))
            val attempts = (1..4).map { async { history.execute(params("delete-once"), true) } }.awaitAll()
            assertTrue(attempts.all { it.success })
            val receipt = history.execute(mapOf("action" to "mutationStatus", "requestId" to "delete-once"), false)
            assertEquals("completed", receipt.data.get("state").asString)
            assertNull(db.testRunDao().getById("run-a"))
            assertNull(db.testReportDao().getById("r1"))
            assertNull(db.testReportDao().getById("r2"))
            assertFalse(owned.exists())
            assertTrue(other.exists())
            val otherId = history.execute(mapOf("action" to "listReplay"), false).data.getAsJsonArray("records")[0]
                .asJsonObject.get("id").asString
            assertEquals("request_id_conflict", history.execute(params("delete-once") + mapOf("id" to otherId, "confirmId" to otherId), true).errorCode)
            assertNotNull(db.testReportDao().getById("other"))
        }
    }

    @Test fun activePerformancePreventsDeletionAtomically() = runBlocking {
        fixture { db, history, _, _ ->
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "done", name = "done", targetPackage = "org.example",
                status = PerformanceSessionStatus.COMPLETED, sampleIntervalMs = 1000))
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "active", name = "active", targetPackage = "org.example", sampleIntervalMs = 1000))
            val records = history.execute(mapOf("action" to "listPerformance"), false).data.getAsJsonArray("records")
            val id = records.map { it.asJsonObject }.first { it.get("name").asString == "done" }.get("id").asString
            fun request(req: String) = mapOf("action" to "deletePerformance", "id" to id, "confirmId" to id, "requestId" to req)
            assertEquals("performance_active", history.execute(request("active-check"), true).errorCode)
            assertNotNull(db.performanceSessionDao().getById("done"))
            db.performanceSessionDao().finish("active", PerformanceSessionStatus.COMPLETED, 1_000, null)
            assertTrue(history.execute(request("done-delete"), true).success)
            assertNull(db.performanceSessionDao().getById("done"))
            assertNotNull(db.performanceSessionDao().getById("active"))
        }
    }

    @Test fun protectedPerformanceArchiveContainsAllBoundedSamples() = runBlocking {
        fixture { db, history, gate, root ->
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "archive", name = "archive", targetPackage = "org.example",
                status = PerformanceSessionStatus.COMPLETED, sampleIntervalMs = 1000, startedAt = 1000, sampleCount = 65))
            repeat(65) { index ->
                db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = "archive", timestampMs = 1000L + index * 1000,
                    appCpuPercent = index.toFloat(), collectionMethod = "fixture"))
            }
            val id = history.execute(mapOf("action" to "listPerformance"), false).data.getAsJsonArray("records")[0].asJsonObject.get("id").asString
            val request = mapOf("action" to "exportPerformance", "id" to id)
            assertEquals("protected_transport_required", history.execute(request, false).errorCode)
            val result = history.execute(request, true)
            assertTrue("archive failed: ${result.errorCode}", result.success)
            assertTrue(result.data.get("generated").asBoolean)
            val archive = File(File(root, "cache"), result.data.get("relative_path").asString)
            assertEquals(archive.length(), result.data.get("byte_size").asLong)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(digest, result.data.get("sha256").asString)
            val entries = mutableMapOf<String, String>()
            java.util.zip.ZipInputStream(archive.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                }
            }
            val cpu = entries.entries.single { it.key.startsWith("appCpu_") }.value
            assertTrue(cpu.contains("65000,64.0"))
            assertEquals(66, cpu.lineSequence().count { it.isNotEmpty() })
            assertTrue(entries.containsKey("session.json"))
            assertNotNull(db.performanceSessionDao().getById("archive"))
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "active-export", name = "active-export", targetPackage = "org.example", sampleIntervalMs = 1000))
            val active = history.execute(mapOf("action" to "listPerformance"), false).data.getAsJsonArray("records")
                .map { it.asJsonObject }.first { it.get("name").asString == "active-export" }.get("id").asString
            assertEquals("performance_active", history.execute(mapOf("action" to "exportPerformance", "id" to active), true).errorCode)
            assertEquals(1, archive.parentFile!!.listFiles()!!.size)
            val repository = PerformanceSessionRepository(db.performanceSessionDao(), db.performanceSampleDao(), db.performanceResponseEventDao(), Gson(), db.performanceResetEventDao())
            val limited = java.io.ByteArrayOutputStream()
            assertEquals(HistoryArchiveResult.TOO_MANY_ITEMS, repository.exportHistoryCsvZip("archive", limited, 64))
            assertEquals(0, limited.size())
            db.performanceSessionDao().upsert(requireNotNull(db.performanceSessionDao().getById("archive")).copy(sampleCount = 64))
            assertEquals("archive_changed", history.execute(request, true).errorCode)
            assertEquals(1, archive.parentFile!!.listFiles()!!.size)
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "budget", name = "budget", targetPackage = "org.example",
                status = PerformanceSessionStatus.COMPLETED, sampleIntervalMs = 1000, sampleCount = 1))
            db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = "budget", timestampMs = 1,
                processesJson = "[]", collectionMethod = "fixture"))
            db.performanceResponseEventDao().insertAll(listOf(PerformanceResponseEventEntity(sessionId = "budget", clickedAtMs = 1,
                sourceLabel = "中", responseTimeMs = 1, refreshTimeMs = 1, changeEventCount = 1)))
            val tooLarge = java.io.ByteArrayOutputStream()
            assertEquals(HistoryArchiveResult.TEXT_LIMIT, repository.exportHistoryCsvZip("budget", tooLarge, 10, 4))
            assertEquals(0, tooLarge.size())
            assertEquals(HistoryArchiveResult.EXPORTED, repository.exportHistoryCsvZip("budget", java.io.ByteArrayOutputStream(), 10, 5))
        }
    }

    @Test fun performanceHistoryExposesGeneratedBoundedCsvWithoutPretendingOriginalFiles() = runBlocking {
        fixture { db, history, _, _ ->
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "csv", name = "csv", targetPackage = "org.example", sampleIntervalMs = 1000, startedAt = 1000, sampleCount = 65))
            repeat(65) { db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = "csv", timestampMs = 1000L + it * 1000, appCpuPercent = it.toFloat(), batteryCurrentMa = -it.toFloat(), batteryPowerMw = -2f * it, deviceRxBytes = if (it == 40) 0 else 1024L + it * 1024, collectionMethod = "fixture", processesJson = """[{"pid":123,"name":"fixture-private-name","cpuPercent":4.5}]""")) }
            db.performanceResponseEventDao().insertAll((0..64).map { PerformanceResponseEventEntity(sessionId = "csv", clickedAtMs = 2000L + it, responseTimeMs = 42, refreshTimeMs = 51, changeEventCount = 1) })
            val id = history.execute(mapOf("action" to "listPerformance"), false).data.getAsJsonArray("records")[0].asJsonObject.get("id").asString
            val detail = history.execute(mapOf("action" to "getPerformance", "id" to id), false).data
            assertEquals(64, detail.get("generatedCsvSampleCount").asInt)
            assertTrue(detail.get("generatedCsvSamplesTruncated").asBoolean)
            assertFalse(detail.get("filesAvailable").asBoolean)
            val csv = detail.getAsJsonArray("generatedCsvPreviews").map { it.asJsonObject }.single { it.get("fileName").asString.startsWith("appCpu_") }
            assertTrue(csv.get("generated").asBoolean); assertFalse(csv.get("pathAvailable").asBoolean)
            assertTrue("Each generated preview must reflect truncated source data", csv.get("truncated").asBoolean)
            assertTrue(csv.get("text").asString.contains("1000,0.0"))
            assertFalse(csv.get("text").asString.contains("65000,64.0"))
            val compat = detail.getAsJsonArray("files").map { it.asJsonObject }
                .single { it.get("fileName").asString.startsWith("appCpu_") }
            assertTrue(compat.get("generated").asBoolean)
            assertFalse(compat.get("pathAvailable").asBoolean)
            assertEquals("appCpu", compat.get("name").asString)
            assertEquals("CPU", compat.get("source").asString)
            assertEquals(csv.get("text").asString, compat.getAsJsonObject("preview").get("text").asString)
            assertEquals(csv.get("text").asString.toByteArray(Charsets.UTF_8).size, csv.get("sizeBytes").asInt)
            assertEquals(csv.get("sizeBytes").asInt, compat.get("sizeBytes").asInt)
            assertTrue(compat.getAsJsonObject("preview").get("truncated").asBoolean)
            assertTrue(detail.get("filesTruncated").asBoolean)
            val network = detail.getAsJsonArray("files").map { it.asJsonObject }
                .single { it.get("fileName").asString.startsWith("sessionDeviceRx_") }.getAsJsonObject("preview")
            assertTrue(network.getAsJsonObject("counterStatus").get("counterReset").asBoolean)
            assertEquals(41000L, network.getAsJsonObject("counterStatus").get("resetTimestampMs").asLong)
            val battery = detail.getAsJsonArray("generatedCsvPreviews").map { it.asJsonObject }
            val discharge = battery.single { it.get("fileName").asString.startsWith("batteryDischargeCurrent_") }.get("text").asString
            val average = battery.single { it.get("fileName").asString.startsWith("batteryAverageCurrent_") }.get("text").asString
            val dischargeAverage = battery.single { it.get("fileName").asString.startsWith("batteryDischargeAverageCurrent_") }.get("text").asString
            assertTrue(discharge.contains("64000,63.0")); assertFalse(discharge.contains("65000,64.0"))
            assertTrue(average.contains("64000,-31.5")); assertFalse(average.contains("65000,-32.0"))
            assertTrue(dischargeAverage.contains("64000,31.5")); assertFalse(dischargeAverage.contains("65000,32.0"))
            assertEquals(64, detail.get("generatedCsvResponseCount").asInt)
            assertTrue(detail.get("generatedCsvResponsesTruncated").asBoolean)
            val response = detail.getAsJsonArray("generatedCsvPreviews").map { it.asJsonObject }.single { it.get("fileName").asString.startsWith("responseTime_") }
            assertTrue(response.get("text").asString.contains("2000,42"))
            val process = detail.getAsJsonArray("generatedCsvPreviews").map { it.asJsonObject }.single { it.get("fileName").asString.startsWith("pid123p0-cpu_") }
            assertTrue(process.get("text").asString.contains("1000,4.5"))
            assertFalse(process.toString().contains("fixture-private-name"))
        }
    }

    @Test fun manyProcessMetricsDoNotCrowdOutResponsePreviews() = runBlocking {
        fixture { db, history, _, _ ->
            db.performanceSessionDao().upsert(PerformanceSessionEntity(id = "many", name = "many", targetPackage = "org.example", sampleIntervalMs = 1000, startedAt = 1000, sampleCount = 1))
            val processes = (1..16).map { com.alipay.pi.data.model.ProcessPerformance(it, "fixture-$it", 1f, 2f, 3f, 4f, 5f, 6) }
            db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = "many", timestampMs = 1000, collectionMethod = "fixture", processesJson = Gson().toJson(processes)))
            db.performanceResponseEventDao().insertAll(listOf(PerformanceResponseEventEntity(sessionId = "many", clickedAtMs = 2000, responseTimeMs = 42, refreshTimeMs = 51, changeEventCount = 1)))
            val id = history.execute(mapOf("action" to "listPerformance"), false).data.getAsJsonArray("records")[0].asJsonObject.get("id").asString
            val data = history.execute(mapOf("action" to "getPerformance", "id" to id), false).data
            val names = data.getAsJsonArray("generatedCsvPreviews").map { it.asJsonObject.get("fileName").asString }
            assertEquals(64, names.size); assertTrue(data.get("generatedCsvFilesTruncated").asBoolean)
            assertTrue(names.any { it.startsWith("responseTime_") }); assertTrue(names.any { it.startsWith("refreshTime_") })
            assertTrue(names.any { it.startsWith("pid") })
        }
    }

    @Test fun historyLogPreviewEnforcesReportOwnershipAndProtectedTransport() = runBlocking {
        fixture { db, history, _, root ->
            val dir = File(root, "test_logcat").apply { mkdirs() }
            val own = File(dir, "owned.logcat").apply { writeText("token=secret-value\n" + "A".repeat(70_000)) }
            val foreign = File(dir, "other.logcat").apply { writeText("foreign-private-data") }
            val link = File(dir, "link.logcat")
            android.system.Os.symlink(foreign.absolutePath, link.absolutePath)
            db.testReportDao().upsert(TestReportEntity(id = "owned", caseId = "c1", caseName = "owned", status = "passed", logcatPath = own.absolutePath))
            db.testReportDao().upsert(TestReportEntity(id = "wrong", caseId = "c2", caseName = "wrong", status = "passed", logcatPath = foreign.absolutePath))
            db.testReportDao().upsert(TestReportEntity(id = "link", caseId = "c3", caseName = "link", status = "passed", logcatPath = link.absolutePath))
            val records = history.execute(mapOf("action" to "listReplay"), false).data.getAsJsonArray("records")
            fun id(name: String) = records.map { it.asJsonObject }.first { it.get("caseName").asString == name }.get("id").asString
            val unprotected = history.execute(mapOf("action" to "getReplay", "id" to id("owned")), false).data
            val log = unprotected.getAsJsonArray("reports")[0].asJsonObject.getAsJsonObject("log")
            assertFalse(log.get("contentAvailable").asBoolean); assertFalse(log.has("text"))
            val protected = history.execute(mapOf("action" to "getReplay", "id" to id("owned")), true).data
            val preview = protected.getAsJsonArray("reports")[0].asJsonObject.getAsJsonObject("log")
            assertTrue(preview.get("truncated").asBoolean)
            assertFalse(preview.get("text").asString.contains("secret-value"))
            assertTrue(preview.get("text").asString.contains("[REDACTED]"))
            assertEquals(1, protected.getAsJsonArray("files").size())
            for (name in listOf("wrong", "link")) {
                val data = history.execute(mapOf("action" to "getReplay", "id" to id(name)), true).data
                assertEquals(0, data.getAsJsonArray("files").size())
                assertFalse(data.toString().contains("foreign-private-data"))
            }
        }
    }

    @Test fun screenshotPreviewOnlyReadsOwnedPngForProtectedCaller() = runBlocking {
        fixture { db, history, _, root ->
            val dir = File(root, "test_screenshots/owned").apply { mkdirs() }
            val file = File(dir, "step.png")
            val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
            try { bitmap.eraseColor(Color.WHITE); file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } } finally { bitmap.recycle() }
            val foreign = File(root, "test_screenshots/other/step.png").apply { parentFile!!.mkdirs(); file.copyTo(this) }
            val link = File(dir, "link.png"); android.system.Os.symlink(foreign.absolutePath, link.absolutePath)
            val paths = com.google.gson.JsonArray().apply {
                add("malformed-step")
                listOf(file, foreign, link).forEach { add(com.google.gson.JsonObject().apply { addProperty("screenshotPath", it.absolutePath) }) }
            }
            db.testReportDao().upsert(TestReportEntity(id = "owned", caseId = "c", caseName = "owned", status = "passed", stepsResultJson = Gson().toJson(paths)))
            val id = history.execute(mapOf("action" to "listReplay"), false).data.getAsJsonArray("records")[0].asJsonObject.get("id").asString
            val public = history.execute(mapOf("action" to "getReplay", "id" to id), false).data.getAsJsonArray("reports")[0].asJsonObject
            assertFalse(public.has("screenshotPreviews"))
            val protected = history.execute(mapOf("action" to "getReplay", "id" to id), true).data.getAsJsonArray("reports")[0].asJsonObject
            val images = protected.getAsJsonArray("screenshotPreviews"); assertEquals(1, images.size())
            val image = images[0].asJsonObject; assertEquals("step.png", image.get("fileName").asString)
            assertEquals(0, protected.get("reportIndex").asInt)
            assertEquals(1, protected.getAsJsonArray("steps")[0].asJsonObject.get("stepIndex").asInt)
            assertEquals(0, image.get("reportIndex").asInt); assertEquals(1, image.get("stepIndex").asInt)
            assertTrue(Base64.decode(image.get("image").asString, Base64.NO_WRAP).size > 0)
            val request = mapOf("action" to "getReplayScreenshot", "id" to id, "reportIndex" to image.get("reportIndex").asString, "stepIndex" to image.get("stepIndex").asString)
            assertEquals("protected_transport_required", history.execute(request, false).errorCode)
            val original = history.execute(request, true); assertTrue(original.success)
            val copy = File(root, "cache/" + original.data.get("relative_path").asString)
            assertArrayEquals(file.readBytes(), copy.readBytes())
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(copy.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(digest, original.data.get("sha256").asString)
            assertEquals(file.length(), original.data.get("byte_size").asLong)
            assertEquals("screenshot_not_found", history.execute(request + ("stepIndex" to "2"), true).errorCode)
            assertEquals("screenshot_not_found", history.execute(request + ("stepIndex" to "3"), true).errorCode)
        }
    }

    @Test fun noisyScreenshotsAreResizedAndExcessIsReported() = runBlocking {
        fixture { db, history, _, root ->
            val dir = File(root, "test_screenshots/noisy").apply { mkdirs() }
            val bitmap = Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888)
            val files = try {
                val random = java.util.Random(1234)
                bitmap.setPixels(IntArray(360 * 360) { Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }, 0, 360, 0, 0, 360, 360)
                (1..5).map { index -> File(dir, "step$index.png").apply { outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
            } finally { bitmap.recycle() }
            val steps = files.map { com.google.gson.JsonObject().apply { addProperty("screenshotPath", it.absolutePath) } }
            db.testReportDao().upsert(TestReportEntity(id = "noisy", caseId = "c", caseName = "noisy", status = "passed", stepsResultJson = Gson().toJson(steps)))
            val id = history.execute(mapOf("action" to "listReplay"), false).data.getAsJsonArray("records")[0].asJsonObject.get("id").asString
            val report = history.execute(mapOf("action" to "getReplay", "id" to id), true).data.getAsJsonArray("reports")[0].asJsonObject
            val images = report.getAsJsonArray("screenshotPreviews")
            assertEquals(4, images.size()); assertTrue(report.get("screenshotPreviewsTruncated").asBoolean)
            assertTrue(images[0].asJsonObject.get("width").asInt < 360)
            assertTrue(Base64.decode(images[0].asJsonObject.get("image").asString, Base64.NO_WRAP).size <= 32 * 1024)
        }
    }

    @Test fun orphanReportCannotDeleteOtherRecordsEvidenceOrSharedLog() = runBlocking {
        fixture { db, history, _, root ->
            val unrelated = File(root, "test_screenshots/other/frame.png").apply { parentFile!!.mkdirs(); writeText("other") }
            val shared = File(root, "test_logcat/run_missing.logcat").apply { parentFile!!.mkdirs(); writeText("shared") }
            val own = File(root, "test_screenshots/orphan/frame.png").apply { parentFile!!.mkdirs(); writeText("own") }
            db.testReportDao().upsert(TestReportEntity(id = "orphan", caseId = "c", caseName = "legacy", status = "passed",
                runId = "missing", logcatPath = unrelated.absolutePath,
                evidenceManifestPath = File(unrelated.parentFile, "evidence.json").absolutePath))
            val listed = history.execute(mapOf("action" to "listReplay"), false)
            val id = listed.data.getAsJsonArray("records")[0].asJsonObject.get("id").asString
            val result = history.execute(mapOf("action" to "deleteReplay", "id" to id, "confirmId" to id, "requestId" to "orphan-delete"), true)
            assertTrue(result.success)
            assertNull(db.testReportDao().getById("orphan"))
            assertFalse(own.exists())
            assertTrue(unrelated.exists())
            assertTrue(shared.exists())
        }
    }

    @Test fun unsafeStoredIdentifierIsRejectedBeforeDeletingEvidence() = runBlocking {
        fixture { db, history, _, root ->
            db.testRunDao().upsert(TestRunEntity(id = "../untrusted", name = "unsafe", status = "passed"))
            val sentinel = File(root, "test_screenshots/sentinel/frame.png").apply { parentFile!!.mkdirs(); writeText("other") }
            val id = history.execute(mapOf("action" to "listReplay"), false).data.getAsJsonArray("records")[0]
                .asJsonObject.get("id").asString
            val result = history.execute(mapOf("action" to "deleteReplay", "id" to id, "confirmId" to id, "requestId" to "unsafe"), true)
            assertEquals("unsafe_record", result.errorCode)
            assertNotNull(db.testRunDao().getById("../untrusted"))
            assertTrue(sentinel.exists())
        }
    }
}
