package com.alipay.pi.testing

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.io.File

@RunWith(AndroidJUnit4::class)
class LegacyHistoryDocumentsInstrumentedTest {
    @Test fun readsMoreThanEightMiBOfLegacyChartAsStream() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "legacy-history-huge-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(preferences, mode)
        }
        try {
            val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-chart-huge")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", tree.toString()).commit()
            val store = LegacyHistoryStore(context)
            val chart = store.performanceChart(store.records("performance").single(), "cpu_app_1000_2000.csv")
            assertEquals(9_000, chart.sampleCount)
            assertEquals(10f, chart.max, 0f)
            assertTrue(chart.points.size <= 2_002)
            assertEquals("中".repeat(500), chart.points.first().extra)
            val excessive = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-chart-excess")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", excessive.toString()).commit()
            val excessiveRecord = store.records("performance").single()
            assertThrows(java.io.IOException::class.java) { store.performanceChart(excessiveRecord, "cpu_app_1000_2000.csv") }
        } finally { base.deleteSharedPreferences(preferences) }
    }
    @Test fun readsLargePerformanceChartThroughDocumentProvider() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "legacy-history-chart-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(preferences, mode)
        }
        try {
            val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-chart-large")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", tree.toString()).commit()
            val store = LegacyHistoryStore(context)
            val chart = store.performanceChart(store.records("performance").single(), "cpu_app_1000_2000.csv")
            assertEquals(20_000, chart.sampleCount)
            assertTrue(chart.points.size <= 2_002)
            assertEquals(-0.0005, chart.average, 0.0000001)
            assertEquals(-0.01, chart.integral, 0.0000001)
            assertTrue(chart.points.any { it.value == 10f } && chart.points.any { it.value == -20f })
        } finally { base.deleteSharedPreferences(preferences) }
    }
    @Test fun protectedSchemeDeletesAuthorizedDisposableHistory() = runBlocking {
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("disposableLegacyDelete") == "1")
        val app = ApplicationProvider.getApplicationContext<Context>()
        val records = LegacyHistoryStore(app).records("replay")
        assertEquals(1, records.size)
        assertEquals("test", records.single().folder.name)
        val id = records.single().id
        val router = dagger.hilt.android.EntryPointAccessors.fromApplication(app.applicationContext,
            com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java).workflow()
        val uri = "solopi://startaction/history?action=deleteReplay&id=$id&confirmId=$id&requestId=disposable-delete"
        val result = router.executeProtected(uri)
        assertTrue(result.message, result.success)
        assertTrue(result.data.get("deleted").asBoolean)
        assertEquals(2, result.data.get("deletedFiles").asInt)
        assertEquals(result.data, router.executeProtected(uri).data)
        assertTrue(LegacyHistoryStore(app).records("replay").isEmpty())
        val performance = LegacyHistoryStore(app).records("performance").single()
        val perfId = performance.id
        val gate = dagger.hilt.android.EntryPointAccessors.fromApplication(app.applicationContext,
            com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java).gate()
        assertTrue(gate.tryStartPerformance())
        try {
            val active = router.executeProtected("solopi://startaction/history?action=deletePerformance&id=$perfId&confirmId=$perfId&requestId=active-performance")
            assertFalse(active.success)
            assertEquals("performance_active", active.errorCode)
            assertEquals(1, LegacyHistoryStore(app).records("performance").size)
        } finally { gate.finishPerformance() }
        val perfUri = "solopi://startaction/history?action=deletePerformance&id=$perfId&confirmId=$perfId&requestId=delete-performance"
        val deleted = router.executeProtected(perfUri)
        assertTrue(deleted.message, deleted.success)
        assertEquals(1, deleted.data.get("deletedFiles").asInt)
        assertEquals(deleted.data, router.executeProtected(perfUri).data)
        assertTrue(LegacyHistoryStore(app).records("performance").isEmpty())
    }

    @Test fun writeGrantRejectsDifferentTreeWithoutChangingSelection() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "legacy-history-fixture-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(preferences, mode)
        }
        try {
            val selected = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root")
            val other = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-bad")
            val prefs = context.getSharedPreferences("ignored", Context.MODE_PRIVATE)
            prefs.edit().putString("uri", selected.toString()).commit()
            assertThrows(IllegalArgumentException::class.java) { LegacyHistoryStore.grantWrite(context, other) }
            assertEquals(selected.toString(), prefs.getString("uri", null))
            assertFalse(prefs.contains("write_owned"))
        } finally { base.deleteSharedPreferences(preferences) }
    }

    @Test fun duplicateLegacyFoldersAreRejected() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "legacy-history-fixture-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(preferences, mode)
        }
        try {
            val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-duplicate")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", tree.toString()).commit()
            assertThrows(java.io.IOException::class.java) { LegacyHistoryStore(context).records("replay") }
        } finally {
            base.deleteSharedPreferences(preferences)
        }
    }

    @Test fun damagedAndOversizedFilesAreMarked() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "legacy-history-fixture-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(preferences, mode)
        }
        try {
            val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-bad")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", tree.toString()).commit()
            val store = LegacyHistoryStore(context)
            val detail = store.detail(store.records("replay").single())
            assertEquals("content_limit", detail.getAsJsonObject("device").get("reason").asString)
            assertFalse(detail.getAsJsonObject("device").has("content"))
            assertEquals("invalid_json", detail.getAsJsonObject("steps").get("errorCode").asString)
            assertTrue(detail.getAsJsonObject("log").get("truncated").asBoolean)
            val csv = store.detail(store.records("performance").single()).getAsJsonArray("files")[0].asJsonObject.getAsJsonObject("preview")
            assertTrue(csv.get("truncated").asBoolean)
            assertEquals(64 * 1024, csv.get("text").asString.length)
        } finally {
            base.deleteSharedPreferences(preferences)
        }
    }

    @Test fun coordinatorMergesAndProtectsLegacyRecords() = runBlocking {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "legacy-history-fixture-${UUID.randomUUID()}"
        val root = File(base.cacheDir, preferences).apply { check(mkdir()) }
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(preferences, mode)
            override fun getFilesDir(): File = root
            override fun getCacheDir(): File = root
        }
        val db = Room.inMemoryDatabaseBuilder(base, AppDatabase::class.java).build()
        try {
            val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", tree.toString()).commit()
            val gson = Gson()
            val tests = TestRepository(db.testCaseDao(), db.testReportDao(), db.testRunDao(), gson, EvidenceStorage(root))
            val performance = PerformanceSessionRepository(db.performanceSessionDao(), db.performanceSampleDao(), db.performanceResponseEventDao(), gson, db.performanceResetEventDao())
            val history = HistoryWorkflowCoordinator(tests, performance, TestOperationGate(), gson, context)
            db.testRunDao().upsert(TestRunEntity(id = "room-run", name = "Room", status = "passed", createdAt = 3000))
            val list = history.execute(mapOf("action" to "listReplay", "limit" to "1"), false).data
            assertEquals(2, list.get("total").asInt)
            assertTrue(list.get("truncated").asBoolean)
            assertEquals("Room", list.getAsJsonArray("records")[0].asJsonObject.get("caseName").asString)
            val id = LegacyHistoryFormat.id("replay", "sample")
            val detail = history.execute(mapOf("action" to "getReplay", "id" to id), true)
            assertEquals("fixture", detail.data.getAsJsonObject("info").get("caseName").asString)
            assertEquals("fixture", detail.data.getAsJsonObject("device").getAsJsonObject("content").get("model").asString)
            assertEquals("step-1", detail.data.getAsJsonObject("steps").getAsJsonArray("content")[0].asJsonObject.get("id").asString)
            assertEquals("click", detail.data.getAsJsonObject("actions").getAsJsonArray("content")[0].asJsonObject.get("action").asString)
            assertEquals("fixture log", detail.data.getAsJsonObject("log").get("text").asString)
            val denial = history.execute(mapOf("action" to "deleteReplay", "id" to id, "confirmId" to id, "requestId" to "fixture"), true)
            assertFalse(denial.success)
            assertEquals("legacy_write_permission_unavailable", denial.errorCode)
            assertEquals(0, denial.data.get("deletedFiles").asInt)
            val repeated = history.execute(mapOf("action" to "deleteReplay", "id" to id, "confirmId" to id, "requestId" to "fixture"), true)
            assertEquals(denial.data, repeated.data)
            assertEquals(1, LegacyHistoryStore(context).records("replay").size)
            val perf = history.execute(mapOf("action" to "listPerformance"), false).data.getAsJsonArray("records")
            assertEquals(1, perf.size())
            val perfDetail = history.execute(mapOf("action" to "getPerformance", "id" to perf[0].asJsonObject.get("id").asString), false)
            assertTrue(perfDetail.data.getAsJsonArray("files")[0].asJsonObject.getAsJsonObject("preview").get("text").asString.contains("1000,42"))
        } finally {
            db.close()
            base.deleteSharedPreferences(preferences)
            root.deleteRecursively()
        }
    }

    @Test fun readsReplayAndPerformanceThroughDocumentProvider() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val preferences = "legacy-history-fixture-${UUID.randomUUID()}"
        val context = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = base.getSharedPreferences(preferences, mode)
        }
        try {
            val tree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", tree.toString()).commit()
            val store = LegacyHistoryStore(context)
            val replay = store.records("replay").single()
            assertEquals(LegacyHistoryFormat.id("replay", "sample"), replay.id)
            val denied = store.deleteRecord(replay)
            assertFalse(denied.success)
            assertEquals(0, denied.deletedFiles)
            assertEquals("legacy_write_permission_unavailable", denied.error)
            assertEquals(1, store.records("replay").size)
            assertEquals("fixture", store.summary(replay).get("caseName").asString)
            val screenshots = store.detail(replay).getAsJsonArray("screenshots")
            assertEquals(4, screenshots.size())
            assertTrue(screenshots[0].asJsonObject.has("image"))
            assertTrue(screenshots[1].asJsonObject.get("unavailable").asBoolean)
            assertTrue(screenshots[2].asJsonObject.get("unavailable").asBoolean)
            assertTrue(screenshots[3].asJsonObject.has("image"))
            val large = store.screenshot(replay, 3)
            assertEquals(512, large?.width)
            large?.recycle()
            val full = store.screenshot(replay, 0)
            assertNotNull(full)
            assertEquals(4, full!!.width)
            assertEquals(3, full.height)
            full.recycle()
            assertNull(store.screenshot(replay, 1))
            assertNull(store.screenshot(replay, 2))
            assertNull(store.screenshot(replay, 8))
            val manyInfo = replay.info!!.deepCopy().apply {
                add("screenshots", com.google.gson.JsonArray().apply {
                    repeat(9) { add(com.google.gson.JsonObject().apply { addProperty("name", "shot-$it"); addProperty("file", "shot.png") }) }
                })
            }
            val many = replay.copy(info = manyInfo)
            val secondPage = store.screenshotPage(many, 8)
            assertEquals(1, secondPage.size())
            assertEquals(8, secondPage[0].asJsonObject.get("index").asInt)
            val ninth = store.screenshot(many, 8)
            assertNotNull(ninth)
            ninth?.recycle()
            val otherTree = DocumentsContract.buildTreeDocumentUri("com.alipay.pi.debug.legacyfixture", "root-bad")
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", otherTree.toString()).commit()
            assertEquals("fixture", store.detail(replay).getAsJsonObject("device").getAsJsonObject("content").get("model").asString)
            context.getSharedPreferences("ignored", Context.MODE_PRIVATE).edit().putString("uri", tree.toString()).commit()
            val performance = store.records("performance").single()
            val preview = store.detail(performance).getAsJsonArray("files")[0].asJsonObject.getAsJsonObject("preview")
            assertTrue(preview.get("text").asString.contains("1000,42"))
            assertEquals("GBK", preview.get("charset").asString)
            assertFalse(preview.get("truncated").asBoolean)
            LegacyHistoryStore.setCsvCharset(context, "UTF-8")
            val utf8 = store.detail(performance).getAsJsonArray("files")[0].asJsonObject.getAsJsonObject("preview")
            assertEquals("UTF-8", utf8.get("charset").asString)
            assertTrue(utf8.get("text").asString.contains("中文"))
            assertThrows(Exception::class.java) { LegacyHistoryStore.setCsvCharset(context, "invalid-charset-name!") }
            assertEquals("UTF-8", LegacyHistoryStore.csvCharset(context))
        } finally {
            base.deleteSharedPreferences(preferences)
        }
    }
}
