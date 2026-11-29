package com.alipay.pi.testing

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.DatabaseMigrations
import com.alipay.pi.data.db.PerformanceSampleEntity
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.model.ProcessPerformance
import com.google.gson.Gson
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** One opt-in UUID-scoped fixture; cleanup never enumerates other sessions. */
@RunWith(AndroidJUnit4::class)
class PerformancePreviewCliFixtureInstrumentedTest {
    @Test fun fixture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposablePerformancePreview") == "1")
        val id = requireNotNull(args.getString("fixtureId"))
        require(UUID.fromString(id).toString() == id)
        val sessionId = "preview-fixture-$id"
        val db = Room.databaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java, "pi_db")
            .addMigrations(DatabaseMigrations.MIGRATION_11_12, DatabaseMigrations.MIGRATION_12_13,
                DatabaseMigrations.MIGRATION_13_14, DatabaseMigrations.MIGRATION_14_15,
                DatabaseMigrations.MIGRATION_15_16, DatabaseMigrations.MIGRATION_16_17,
                DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19,
                DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21,
                DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30).build()
        try {
            when (args.getString("stage")) {
                "setup-ui", "setup-wlan-chart" -> {
                    check(db.performanceSessionDao().getById(sessionId) == null)
                    val now = System.currentTimeMillis()
                    db.performanceSessionDao().upsert(PerformanceSessionEntity(id = sessionId, name = sessionId,
                        targetPackage = "com.alipay.pi.test", status = PerformanceSessionStatus.COMPLETED,
                        sampleIntervalMs = 1000, sampleCount = if (args.getString("stage") == "setup-wlan-chart") 2 else 1, startedAt = now - 1000, endedAt = now))
                    val process = ProcessPerformance(1234, "com.example.long.process.name:worker",
                        cpuPercent = 98.2f, pssMb = 32f, vmSizeMb = 128f, vmRssMb = 45f, threadCount = 10,
                        cpuDeviceSharePercent = 24.5f, cpuDeviceShareWithChildrenPercent = 46.3f,
                        wlanNamespaceRxKb = 12.5f, wlanNamespaceTxKb = 8.5f,
                        wlanNamespaceRxKbS = 3f, wlanNamespaceTxKbS = 2f, wlanNamespaceSampledAtMs = now)
                    db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = sessionId,
                        timestampMs = now, appCpuPercent = if (args.getString("stage") == "setup-wlan-chart") 12f else null,
                        legacyFpsEstimate = if (args.getString("stage") == "setup-wlan-chart") 54 else null,
                        legacyJankyFrames = if (args.getString("stage") == "setup-wlan-chart") 3 else null,
                        legacyMaxFrameMs = if (args.getString("stage") == "setup-wlan-chart") 35 else null,
                        legacyJankPercent = if (args.getString("stage") == "setup-wlan-chart") 5f else null,
                        frameSampledAtMs = if (args.getString("stage") == "setup-wlan-chart") now else null,
                        processesJson = Gson().toJson(listOf(process)), collectionMethod = "fixture"))
                    if (args.getString("stage") == "setup-wlan-chart") {
                        db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = sessionId,
                            timestampMs = now - 1000, processesJson = Gson().toJson(listOf(process.copy(
                                wlanNamespaceRxKb = 5f, wlanNamespaceTxKb = 4f, wlanNamespaceSampledAtMs = now - 1000))),
                            collectionMethod = "fixture"))
                    }
                }
                "setup-response" -> {
                    check(db.performanceSessionDao().getById(sessionId) == null)
                    db.performanceSessionDao().upsert(PerformanceSessionEntity(id = sessionId, name = sessionId,
                        targetPackage = "com.alipay.pi.test", status = PerformanceSessionStatus.COMPLETED,
                        sampleIntervalMs = 1000, sampleCount = 0, startedAt = 1000, endedAt = 3000))
                    db.performanceResponseEventDao().insertAll(listOf(
                        PerformanceResponseEventEntity(sessionId = sessionId, clickedAtMs = 1000, responseTimeMs = 0, refreshTimeMs = 20, changeEventCount = 1),
                        PerformanceResponseEventEntity(sessionId = sessionId, clickedAtMs = 3000, responseTimeMs = 30, refreshTimeMs = 50, changeEventCount = 1)))
                }
                "setup-battery" -> {
                    check(db.performanceSessionDao().getById(sessionId) == null)
                    db.performanceSessionDao().upsert(PerformanceSessionEntity(id = sessionId, name = sessionId,
                        targetPackage = "com.alipay.pi.test", status = PerformanceSessionStatus.COMPLETED,
                        sampleIntervalMs = 1000, sampleCount = 2, startedAt = 1000, endedAt = 3000))
                    listOf(-10f, -30f).forEachIndexed { index, value ->
                        db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = sessionId,
                            timestampMs = 1000L + index * 1000, batteryCurrentMa = value,
                            batteryPowerMw = value * 4f, batteryVoltageMv = 4000 + index * 10,
                            batteryTemperatureC = 25f, collectionMethod = "fixture"))
                    }
                }
                "setup" -> {
                    check(db.performanceSessionDao().getById(sessionId) == null)
                    db.performanceSessionDao().upsert(PerformanceSessionEntity(id = sessionId, name = sessionId,
                        targetPackage = "com.alipay.pi.test", status = PerformanceSessionStatus.COMPLETED,
                        sampleIntervalMs = 1000, sampleCount = 65, startedAt = 1000, endedAt = 66000))
                    val processes = (1..17).map { ProcessPerformance(it, "com.example.long.process.name:worker-$it", 98.2f, 2f, 3f, 4f, 5f, 6, 24.5f) }
                    repeat(65) { index ->
                        db.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = sessionId,
                            timestampMs = 1000L + index * 1000, appCpuPercent = index.toFloat(),
                            processesJson = Gson().toJson(processes), collectionMethod = "fixture"))
                    }
                }
                "cleanup" -> {
                    val session = db.performanceSessionDao().getById(sessionId)
                    if (session != null) {
                        check(session.name == sessionId && session.targetPackage == "com.alipay.pi.test" &&
                            session.status == PerformanceSessionStatus.COMPLETED)
                        db.performanceSessionDao().delete(sessionId)
                    }
                }
                else -> error("Unknown fixture stage")
            }
        } finally { db.close() }
    }
}
