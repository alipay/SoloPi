package com.alipay.pi.cli

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.model.PostProcessStatus
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStepResult
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class HarnessEvidenceExporterInstrumentedTest {
    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var repository: TestRepository
    private lateinit var exporter: HarnessEvidenceExporter
    private lateinit var testRoot: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = TestRepository(
            database.testCaseDao(),
            database.testReportDao(),
            database.testRunDao(),
            Gson(),
            com.alipay.pi.testing.EvidenceStorage(context.filesDir)
        )
        exporter = HarnessEvidenceExporter(context, repository, Gson())
        testRoot = File(context.cacheDir, "harness-export-test-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        database.close()
        testRoot.deleteRecursively()
    }

    @Test
    fun exportContainsCompleteManifestAndSanitizedEvidence() {
        runBlocking {
            val files = evidenceFiles("complete")
            val runId = saveRunWithReport(files)

            val exported = requireNotNull(exporter.exportRun(runId))
            val archive = File(context.cacheDir, exported.relativePath)
            ZipFile(archive).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                assertTrue("manifest.json" in names)
                assertTrue("run-summary.json" in names)
                assertTrue("failure-context.json" in names)
                val manifest = JsonParser.parseReader(zip.getInputStream(zip.getEntry("manifest.json")).reader())
                    .asJsonObject
                assertEquals(0, manifest.getAsJsonArray("missingEvidence").size())
                val uiEntry = names.first { it.contains("ui-tree") }
                val uiText = zip.getInputStream(zip.getEntry(uiEntry)).reader().readText()
                assertFalse(uiText.contains("session-value"))
                assertTrue(uiText.contains("[REDACTED]"))
            }
            assertTrue(exported.byteSize > 0)
            assertEquals(64, exported.sha256.length)
            archive.delete()
        }
    }

    @Test
    fun repeatedStepEvidenceKeepsItsResultIndexWhenEarlierFileIsMissing() = runBlocking {
        val files = evidenceFiles("repeat")
        val nextTree = File(testRoot, "repeat/next.json").apply { writeText("{\"version\":2}") }
        val results = listOf(
            TestStepResult(stepId = "same", toolName = "phone_wait", status = TestStepResult.STATUS_PASSED, uiTreePath = files.uiTree.absolutePath),
            TestStepResult(stepId = "same", toolName = "phone_wait", status = TestStepResult.STATUS_PASSED,
                screenshotPath = files.screenshot.absolutePath, uiTreePath = nextTree.absolutePath)
        )
        val runId = saveRunWithReport(files, results)
        val exported = requireNotNull(exporter.exportRun(runId))
        val archive = File(context.cacheDir, exported.relativePath)
        try {
            ZipFile(archive).use { zip ->
                val manifest = JsonParser.parseReader(zip.getInputStream(zip.getEntry("manifest.json")).reader()).asJsonObject
                val entries = manifest.getAsJsonArray("files").map { it.asJsonObject }.filter { it.has("stepIndex") }
                assertEquals(3, entries.size)
                val reportId = requireNotNull(repository.getReportsByRun(runId).single().id)
                assertTrue(entries.all { it.get("reportId").asString == reportId })
                val screenshot = entries.single { it.get("kind").asString == "screenshot" }
                assertEquals(1, screenshot.get("stepIndex").asInt)
                assertEquals(setOf(0, 1), entries.filter { it.get("kind").asString == "ui-tree" }.map { it.get("stepIndex").asInt }.toSet())
                assertTrue(entries.all { zip.getEntry(it.get("path").asString) != null })
                assertTrue(manifest.getAsJsonArray("missingEvidence").any { it.asString.contains("screenshot: not recorded") })
            }
        } finally { archive.delete() }
    }

    @Test
    fun oversizedTextEvidenceIsMissingAndNeverAddedToZip() {
        runBlocking {
            val files = evidenceFiles("oversized")
            RandomAccessFile(files.reportLogcat, "rw").use {
                it.setLength(HarnessEvidenceExporter.MAX_TEXT_EVIDENCE_BYTES + 1)
            }
            val runId = saveRunWithReport(files)

            val exported = requireNotNull(exporter.exportRun(runId))
            val archive = File(context.cacheDir, exported.relativePath)
            ZipFile(archive).use { zip ->
                val manifest = JsonParser.parseReader(zip.getInputStream(zip.getEntry("manifest.json")).reader())
                    .asJsonObject
                val missing = manifest.getAsJsonArray("missingEvidence").map { it.asString }
                assertTrue(missing.any { it.contains("report.logcat") && it.contains("exceeds text evidence limit") })
                assertFalse(zip.entries().asSequence().any { it.name.endsWith("report.logcat") })
            }
            archive.delete()
        }
    }

    private data class EvidenceFiles(
        val aggregateLogcat: File,
        val reportLogcat: File,
        val evidenceManifest: File,
        val screenshot: File,
        val uiTree: File
    )

    private fun evidenceFiles(name: String): EvidenceFiles {
        val root = File(testRoot, name).apply { mkdirs() }
        return EvidenceFiles(
            aggregateLogcat = File(root, "aggregate.logcat").apply { writeText("Android ID: aggregate-id") },
            reportLogcat = File(root, "report.logcat").apply { writeText("Serial Number: serial-value") },
            evidenceManifest = File(root, "evidence.json").apply { writeText("{}") },
            screenshot = File(root, "screen.png").apply { writeBytes(byteArrayOf(1, 2, 3)) },
            uiTree = File(root, "ui-tree.json").apply { writeText("""{"sessionToken":"session-value"}""") }
        )
    }

    private suspend fun saveRunWithReport(files: EvidenceFiles, results: List<TestStepResult>? = null): String {
        val runId = "run-${UUID.randomUUID()}"
        repository.saveRun(
            runId = runId,
            name = "Harness exporter test",
            intent = "verify evidence",
            status = TestStatus.PASSED,
            totalCases = 1,
            totalIterations = 1,
            passedIterations = 1,
            failedIterations = 0,
            durationMs = 1,
            aggregatePerf = null,
            aggregateLogcat = null,
            aggregateLogcatPath = files.aggregateLogcat.absolutePath,
            errorMsg = null
        )
        repository.updateRunPostProcessStatus(runId, PostProcessStatus.COMPLETED)
        repository.saveReport(
            caseId = "case-$runId",
            caseName = "case",
            status = TestStatus.PASSED,
            results = results ?: listOf(
                TestStepResult(
                    stepId = "step",
                    toolName = "phone_wait",
                    status = TestStepResult.STATUS_PASSED,
                    screenshotPath = files.screenshot.absolutePath,
                    uiTreePath = files.uiTree.absolutePath
                )
            ),
            durationMs = 1,
            logcatPath = files.reportLogcat.absolutePath,
            evidenceManifestPath = files.evidenceManifest.absolutePath,
            runId = runId
        )
        return runId
    }
}
