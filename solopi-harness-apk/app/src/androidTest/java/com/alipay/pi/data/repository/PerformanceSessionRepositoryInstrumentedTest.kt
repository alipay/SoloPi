package com.alipay.pi.data.repository

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.db.PerformanceSampleEntity
import com.alipay.pi.testing.PerformanceCollector
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonDeserializer
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PerformanceSessionRepositoryInstrumentedTest {
    private lateinit var database: AppDatabase
    private lateinit var repository: PerformanceSessionRepository

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        repository = PerformanceSessionRepository(
            database.performanceSessionDao(),
            database.performanceSampleDao(),
            database.performanceResponseEventDao(),
            Gson(), database.performanceResetEventDao()
        )
    }

    @After
    fun tearDown() = database.close()

    @Test fun resetEventsObserveOnlyTheirSessionAndReferToPersistedSampleIds() = runBlocking {
        val session = PerformanceSessionEntity(id = "reset-a", name = "A", targetPackage = "fixture", selectedItems = "Battery", sampleIntervalMs = 1000)
        val other = session.copy(id = "reset-b", name = "B")
        repository.createSession(session)
        repository.createSession(other)
        repository.appendSnapshot(session.id, PerformanceCollector.Snapshot(timestampMs = 123, batteryCurrentMa = 2f))
        val sample = repository.getSnapshots(session.id).single()
        val event = requireNotNull(repository.recordReset(session.id, "Battery"))
        assertEquals(sample.sampleId, event.afterSampleId)
        assertEquals(listOf(event), repository.observeResetEvents(session.id).first())
        assertTrue(repository.observeResetEvents(other.id).first().isEmpty())
        val exported = JsonParser.parseString(requireNotNull(repository.exportSessionJson(session.id))).asJsonObject
        assertEquals(event.afterSampleId, exported.getAsJsonArray("resetEvents").single().asJsonObject.get("afterSampleId").asLong)
        assertEquals(sample.sampleId, exported.getAsJsonArray("samples").single().asJsonObject.get("sampleId").asLong)
    }

    @Test fun observedProcessDataParsesOffMainAndKeepsOrder() = runBlocking {
        val onMain = AtomicInteger()
        val parsed = AtomicInteger()
        val gson = GsonBuilder().registerTypeAdapter(com.alipay.pi.data.model.ProcessPerformance::class.java,
            JsonDeserializer<com.alipay.pi.data.model.ProcessPerformance> { json, _, _ ->
                parsed.incrementAndGet()
                if (Looper.myLooper() == Looper.getMainLooper()) onMain.incrementAndGet()
                val obj = json.asJsonObject
                com.alipay.pi.data.model.ProcessPerformance(obj.get("pid").asInt, obj.get("name").asString,
                    cpuPercent = obj.get("cpuPercent").asFloat)
            }).create()
        val subject = PerformanceSessionRepository(database.performanceSessionDao(), database.performanceSampleDao(),
            database.performanceResponseEventDao(), gson, database.performanceResetEventDao())
        val session = PerformanceSessionEntity(id = "thread-check", name = "thread-check", targetPackage = "com.example.target", sampleIntervalMs = 1000)
        subject.createSession(session)
        database.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = session.id, timestampMs = 20,
            processesJson = """[{"pid":2,"name":"second","cpuPercent":4.5}]""", collectionMethod = "fixture"))
        database.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = session.id, timestampMs = 10,
            processesJson = """[{"pid":1,"name":"first","cpuPercent":2.5}]""", collectionMethod = "fixture"))
        val snapshots = withContext(Dispatchers.Main) { subject.observeSnapshots(session.id).first { it.size == 2 } }
        assertEquals(2, parsed.get())
        assertEquals(0, onMain.get())
        assertEquals(listOf(10L, 20L), snapshots.map { it.timestampMs })
        assertEquals(listOf("first", "second"), snapshots.map { it.processes!!.single().name })
        assertEquals(4.5f, snapshots.last().processes!!.single().cpuPercent!!, 0f)
    }

    @Test fun latestMetricSamplesPreserveTimesAndUnavailableValues() = runBlocking {
        val session = PerformanceSessionEntity(id = "sparse", name = "sparse", targetPackage = "com.example.target", sampleIntervalMs = 1000)
        repository.createSession(session)
        repository.appendSnapshot(session.id, PerformanceCollector.Snapshot(timestampMs = 100, totalCpuPercent = 10f), "CPU")
        repository.appendSnapshot(session.id, PerformanceCollector.Snapshot(timestampMs = 200, appPssMb = 25f), "Memory")
        repository.appendSnapshot(session.id, PerformanceCollector.Snapshot(timestampMs = 300), "CPU")
        repository.appendSnapshot(session.id, PerformanceCollector.Snapshot(timestampMs = 150, totalCpuPercent = 50f), "CPU")
        val latest = repository.latestMetricSnapshots(session.id)
        assertEquals(setOf("CPU", "Memory"), latest.keys)
        assertEquals(300L, latest.getValue("CPU").timestampMs)
        assertNull(latest.getValue("CPU").totalCpuPercent)
        assertEquals(200L, latest.getValue("Memory").timestampMs)
        assertEquals(25f, latest.getValue("Memory").appPssMb!!, 0f)
        assertEquals("CPU", latest.getValue("CPU").metricKey)
    }

    @Test fun legacyProcessJsonDoesNotInventChildCpuMetric() = runBlocking {
        val session = PerformanceSessionEntity(id = "legacy-cpu", name = "legacy", targetPackage = "com.example.target",
            sampleIntervalMs = 1000, startedAt = 1000, endedAt = 3000)
        repository.createSession(session)
        database.performanceSampleDao().insert(PerformanceSampleEntity(sessionId = session.id, timestampMs = 2000,
            processesJson = """[{"pid":42,"name":"legacy","cpuPercent":40.0,"cpuDeviceSharePercent":10.0}]""",
            collectionMethod = "fixture"))
        val process = repository.getSnapshots(session.id).single().processes!!.single()
        assertEquals(10f, process.cpuDeviceSharePercent!!, 0f)
        assertNull(process.cpuDeviceShareWithChildrenPercent)
        val bytes = ByteArrayOutputStream()
        assertTrue(repository.exportSessionCsvZip(session.id, bytes))
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            while (true) names.add((zip.nextEntry ?: break).name)
        }
        assertTrue(names.any { it.contains("-cpuDeviceShare_") })
        assertTrue(names.none { it.contains("-cpuDeviceShareWithChildren_") })
    }

    @Test
    fun csvArchiveReadsStoredSamplesAndResponseEvents() = runBlocking {
        val session = PerformanceSessionEntity(id = "csv", name = "fixture", targetPackage = "com.example.target",
            sampleIntervalMs = 1000, startedAt = 1000)
        repository.createSession(session)
        repository.appendSnapshot(session.id, PerformanceCollector.Snapshot(timestampMs = 2000,
            appPssMb = 12.5f, totalCpuPercent = Float.POSITIVE_INFINITY, cpuTemperatureC = 42.5f,
            frameSampledAtMs = 1900, frameActivity = "com.example.target/com.example.target.Main", legacyFpsEstimate = 50,
            batteryCurrentMa = -10f, batteryPowerMw = -40f,
            processes = listOf(com.alipay.pi.data.model.ProcessPerformance(42, "fixture", cpuPercent = 100f, cpuDeviceSharePercent = 25f, cpuDeviceShareWithChildrenPercent = 30f,
                wlanNamespaceRxKb = 7f, wlanNamespaceRxKbS = 2f, wlanNamespaceSampledAtMs = 1900)),
            collectionMethod = "fixture"))
        repository.appendResponseEvents(listOf(com.alipay.pi.testing.ResponseTimeEventDraft(
            session.id, 2500, "fixture", 30, 60, 1)))
        assertEquals(Float.POSITIVE_INFINITY, repository.getSnapshots(session.id).single().totalCpuPercent!!, 0f)
        val bytes = ByteArrayOutputStream()
        assertTrue(repository.exportSessionCsvZip(session.id, bytes))
        val contents = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                contents[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(contents["appPss_Memory_1000_2500.csv"]!!.contains("2000,12.5,,1.0"))
        assertTrue(contents["legacyFpsEstimate_FPS_1000_2500.csv"]!!.contains("1900,50,com.example.target/com.example.target.Main,0.9"))
        assertEquals("com.example.target/com.example.target.Main", repository.getSnapshots(session.id).single().frameActivity)
        assertTrue(contents["responseTime_Response_1000_2500.csv"]!!.contains("2500,30,,1.5"))
        assertTrue(contents["cpuTemperature_Temperature_1000_2500.csv"]!!.contains("2000,42.5"))
        assertTrue(contents["batteryDischargeCurrent_Battery_1000_2500.csv"]!!.contains("2000,10.0"))
        assertTrue(contents["batteryDischargePower_Battery_1000_2500.csv"]!!.contains("2000,40.0"))
        assertTrue(contents["batteryAverageCurrent_Battery_1000_2500.csv"]!!.contains("2000,-10.0"))
        assertTrue(contents["batteryAveragePower_Battery_1000_2500.csv"]!!.contains("2000,-40.0"))
        assertTrue(contents["batteryDischargeAverageCurrent_Battery_1000_2500.csv"]!!.contains("2000,10.0"))
        assertTrue(contents["batteryDischargeAveragePower_Battery_1000_2500.csv"]!!.contains("2000,40.0"))
        assertTrue(contents["pid42p0-cpuDeviceShare_CPU_1000_2500.csv"]!!.contains("2000,25.0"))
        assertTrue(contents["pid42p0-cpuDeviceShareWithChildren_CPU_1000_2500.csv"]!!.contains("2000,30.0"))
        assertTrue(contents["pid42p0-wlanNamespaceRx_Network_1000_2500.csv"]!!.contains("1900,7.0"))
        assertEquals(7f, repository.getSnapshots(session.id).single().processes!!.single().wlanNamespaceRxKb!!, 0f)
        assertEquals(25f, repository.getSnapshots(session.id).single().processes!!.single().cpuDeviceSharePercent!!, 0f)
        assertEquals(30f, repository.getSnapshots(session.id).single().processes!!.single().cpuDeviceShareWithChildrenPercent!!, 0f)
        assertEquals(42.5f, repository.getSnapshots(session.id).single().cpuTemperatureC!!, 0f)
        assertEquals(1, JsonParser.parseString(contents["session.json"]).asJsonObject.getAsJsonArray("samples").size())
        val sample = JsonParser.parseString(contents["session.json"]).asJsonObject.getAsJsonArray("samples")[0].asJsonObject
        assertTrue(!sample.has("totalCpuPercent") || sample.get("totalCpuPercent").isJsonNull)
        assertTrue(contents.keys.none { it.startsWith("deviceCpu_") })
        assertTrue(JsonParser.parseString(repository.exportSessionJson(session.id)).asJsonObject.getAsJsonArray("samples").size() == 1)
        assertEquals(1, repository.getSnapshots(session.id).size)
        assertEquals(Float.POSITIVE_INFINITY, repository.getSnapshots(session.id).single().totalCpuPercent!!, 0f)
        val missing = ByteArrayOutputStream()
        assertEquals(false, repository.exportSessionCsvZip("missing", missing))
        assertEquals(0, missing.size())
    }

    @Test
    fun appendFinishExportAndDeleteRemainConsistent() = runBlocking {
        val session = PerformanceSessionEntity(
            id = "session-1",
            name = "checkout",
            targetPackage = "com.example.target",
            sampleIntervalMs = 1_000L
        )
        repository.createSession(session)
        repository.appendSnapshot(
            session.id,
            PerformanceCollector.Snapshot(
                timestampMs = 100L,
                fps = 42,
                frameSampledAtMs = 90L,
                legacyFpsEstimate = 57,
                legacyJankyFrames = 2,
                legacyMaxFrameMs = 50,
                legacyJankPercent = 66.5f,
                appPssMb = 10f,
                processVmSizeMb = 128f,
                processVmRssMb = 64f,
                processThreadCount = 12,
                appUidRxBytes = 4096,
                appUidTxBytes = 512,
                appUidTrafficSampledAtMs = 95,
                appUidTrafficPartial = true,
                appUidTrafficSource = "adb_uid",
                appUidRxSpeedKbS = 42.5f,
                appUidTxSpeedKbS = 1.25f,
                collectionMethod = "test"
            )
        )
        repository.appendSnapshot(
            session.id,
            PerformanceCollector.Snapshot(
                timestampMs = 200L,
                appPssMb = 12f,
                appUidTrafficSource = "adb_uid_stats",
                appUidRxBytes = 2048,
                appUidRxSpeedKbS = 2f,
                collectionMethod = "test"
            )
        )
        repository.appendResponseEvents(
            listOf(
                com.alipay.pi.testing.ResponseTimeEventDraft(
                    sessionId = session.id,
                    clickedAtMs = 150L,
                    sourceLabel = "submit",
                    responseTimeMs = 80L,
                    refreshTimeMs = 180L,
                    changeEventCount = 3
                )
            )
        )
        repository.finishSession(session.id, PerformanceSessionStatus.COMPLETED)

        val stored = repository.getSession(session.id)
        assertEquals(PerformanceSessionStatus.COMPLETED, stored?.status)
        assertEquals(2, stored?.sampleCount)
        assertEquals(2, repository.getSnapshots(session.id).size)
        assertEquals(12, repository.getSnapshots(session.id).first().processThreadCount)
        assertEquals(90L, repository.getSnapshots(session.id).first().frameSampledAtMs)
        assertEquals(57, repository.getSnapshots(session.id).first().legacyFpsEstimate)
        assertEquals(2, repository.getSnapshots(session.id).first().legacyJankyFrames)
        assertEquals(50, repository.getSnapshots(session.id).first().legacyMaxFrameMs)
        assertEquals(66.5f, repository.getSnapshots(session.id).first().legacyJankPercent!!, 0f)
        assertEquals(4096L, repository.getSnapshots(session.id).first().appUidRxBytes)
        assertEquals(true, repository.getSnapshots(session.id).first().appUidTrafficPartial)
        assertEquals("adb_uid", repository.getSnapshots(session.id).first().appUidTrafficSource)
        assertEquals(42.5f, repository.getSnapshots(session.id).first().appUidRxSpeedKbS!!, 0f)
        assertEquals("adb_uid_stats", repository.getSnapshots(session.id).last().appUidTrafficSource)

        val exported = JsonParser.parseString(repository.exportSessionJson(session.id)).asJsonObject
        assertEquals(1, exported.get("schemaVersion").asInt)
        assertEquals(2, exported.getAsJsonArray("samples").size())
        assertEquals(4096L, exported.getAsJsonArray("samples")[0].asJsonObject.get("appUidRxBytes").asLong)
        assertEquals(42.5f, exported.getAsJsonArray("samples")[0].asJsonObject.get("appUidRxSpeedKbS").asFloat, 0f)
        assertEquals("adb_uid_stats", exported.getAsJsonArray("samples")[1].asJsonObject.get("appUidTrafficSource").asString)
        assertEquals(90L, exported.getAsJsonArray("samples")[0].asJsonObject.get("frameSampledAtMs").asLong)
        assertEquals(57, exported.getAsJsonArray("samples")[0].asJsonObject.get("legacyFpsEstimate").asInt)
        assertEquals(1, exported.getAsJsonArray("responseEvents").size())

        repository.deleteSession(session.id)
        assertNull(repository.getSession(session.id))
        assertEquals(0, database.performanceSampleDao().getBySession(session.id).size)
        assertEquals(0, database.performanceResponseEventDao().getBySession(session.id).size)
    }

    @Test
    fun latestQueriesKeepSessionsSeparateAndResolveEqualTimestamps() = runBlocking {
        fun session(id: String, startedAt: Long, mode: String?) = PerformanceSessionEntity(
            id = id, name = id, targetPackage = "com.example.target", sampleIntervalMs = 1_000,
            startedAt = startedAt, workflowMode = mode
        )
        repository.createSession(session("workflow", 10, "normal"))
        repository.createSession(session("ordinary", 20, null))
        repository.createSession(session("new-workflow", 30, "display"))
        assertEquals("new-workflow", repository.latestWorkflowSession()?.id)
        assertNull(repository.latestSnapshot("ordinary"))
        repository.appendSnapshot("workflow", PerformanceCollector.Snapshot(timestampMs = 100, appPssMb = 3f, collectionMethod = "test"))
        repository.appendSnapshot("workflow", PerformanceCollector.Snapshot(timestampMs = 200, appPssMb = 4f, collectionMethod = "test"))
        repository.appendSnapshot("workflow", PerformanceCollector.Snapshot(timestampMs = 200, appPssMb = 5f, collectionMethod = "test"))
        repository.appendSnapshot("ordinary", PerformanceCollector.Snapshot(timestampMs = 300, appPssMb = 9f, collectionMethod = "test"))
        repository.appendResponseEvents(listOf(
            com.alipay.pi.testing.ResponseTimeEventDraft("workflow", 10, "first", 20, 30, 1),
            com.alipay.pi.testing.ResponseTimeEventDraft("workflow", 20, "second", 40, 50, 2),
            com.alipay.pi.testing.ResponseTimeEventDraft("ordinary", 30, "other", 60, 70, 3)
        ))
        assertEquals(5f, repository.latestSnapshot("workflow")!!.appPssMb!!, 0f)
        assertEquals(9f, repository.latestSnapshot("ordinary")!!.appPssMb!!, 0f)
        assertNull(repository.latestSnapshot("new-workflow"))
        assertEquals(40L, repository.latestResponseEvent("workflow")?.responseTimeMs)
        assertNull(repository.latestResponseEvent("new-workflow"))
    }
}
