package com.alipay.pi.testing

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.DatabaseMigrations
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSampleEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.io.File
import android.graphics.Bitmap
import android.graphics.Color
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Opt-in fixture for an isolated AVD, scoped to one caller-supplied random UUID. */
@RunWith(AndroidJUnit4::class)
class HistoryCliFixtureInstrumentedTest {
    @Test fun fixture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableHistory") == "1")
        val id = requireNotNull(args.getString("fixtureId"))
        require(UUID.fromString(id).toString() == id)
        val stage = args.getString("stage")
        val runId = "history-cli-$id"
        val reportId = "history-report-$id"
        val performanceId = "history-performance-$id"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val log = File(context.filesDir, "test_logcat/$reportId.logcat")
        val image = File(context.filesDir, "test_screenshots/$reportId/step.png")
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "pi_db")
            .addMigrations(DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19, DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21, DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30).build()
        try {
            when (stage) {
                "setup" -> {
                    check(db.testRunDao().getById(runId) == null && db.testReportDao().getById(reportId) == null)
                    if (args.getString("includeLog") == "1") {
                        log.parentFile!!.mkdirs()
                        check(log.createNewFile())
                        log.writeText("fixture-log-token=fixture-secret\nhello-history-preview")
                    }
                    if (args.getString("includeImage") == "1") {
                        check(image.parentFile!!.mkdirs())
                        check(image.createNewFile())
                        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
                        try { bitmap.eraseColor(Color.CYAN); image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
                        finally { bitmap.recycle() }
                    }
                    db.testRunDao().upsert(TestRunEntity(id = runId, name = runId, status = "passed"))
                    db.testReportDao().upsert(TestReportEntity(id = reportId, caseId = "fixture", caseName = runId,
                        status = "passed", runId = runId, logcatPath = if (args.getString("includeLog") == "1") log.absolutePath else null,
                        stepsResultJson = if (args.getString("includeImage") == "1") JsonArray().apply { add(JsonObject().apply { addProperty("screenshotPath", image.absolutePath) }) }.toString() else "[]"))
                    if (args.getString("includePerformance") == "1") {
                        check(db.performanceSessionDao().getById(performanceId) == null)
                        db.performanceSessionDao().upsert(PerformanceSessionEntity(id = performanceId, name = performanceId,
                            targetPackage = "org.example", status = PerformanceSessionStatus.COMPLETED, sampleIntervalMs = 1000, startedAt = 1000, sampleCount = 65))
                        repeat(65) { index -> db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = performanceId,
                            timestampMs = 1000L + index * 1000, appCpuPercent = index.toFloat(), collectionMethod = "fixture")) }
                    }
                }
                "verify" -> {
                    assertNull(db.testRunDao().getById(runId))
                    assertNull(db.testReportDao().getById(reportId))
                }
                "cleanup" -> {
                    val run = db.testRunDao().getById(runId)
                    val report = db.testReportDao().getById(reportId)
                    check(run == null || run.name == runId)
                    check(report == null || (report.runId == runId && report.caseName == runId))
                    if (report != null) db.testReportDao().delete(reportId)
                    if (run != null) db.testRunDao().delete(runId)
                    if (args.getString("includePerformance") == "1") {
                        val session = db.performanceSessionDao().getById(performanceId)
                        check(session == null || session.name == performanceId)
                        if (session != null) db.performanceSessionDao().delete(performanceId)
                    }
                    if (args.getString("includeLog") == "1" && log.exists()) check(log.delete())
                    if (args.getString("includeImage") == "1") {
                        if (image.exists()) check(image.delete())
                        if (image.parentFile!!.exists()) check(image.parentFile!!.delete())
                    }
                }
                else -> error("Unknown fixture stage")
            }
        } finally { db.close() }
    }
}
