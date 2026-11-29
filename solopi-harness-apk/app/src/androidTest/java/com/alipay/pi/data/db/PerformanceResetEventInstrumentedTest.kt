package com.alipay.pi.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PerformanceResetEventInstrumentedTest {
    @Test fun recordsOnlySelectedRunningMetricsAtCommittedSampleBoundary() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val sessions = db.performanceSessionDao()
            val samples = db.performanceSampleDao()
            val resets = db.performanceResetEventDao()
            sessions.upsert(PerformanceSessionEntity(id = "one", name = "one", targetPackage = "fixture", selectedItems = "Network,Battery", sampleIntervalMs = 1000))
            sessions.upsert(PerformanceSessionEntity(id = "other", name = "other", targetPackage = "fixture", selectedItems = "CPU", sampleIntervalMs = 1000))
            val initial = requireNotNull(resets.recordIfRunning("one", "Network", 1))
            assertEquals(0L, initial.afterSampleId)
            samples.insertAndRefreshCount(PerformanceSampleEntity(sessionId = "one", timestampMs = 100, collectionMethod = "fixture"))
            val sampleId = samples.getBySession("one").single().id
            samples.insertAndRefreshCount(PerformanceSampleEntity(sessionId = "other", timestampMs = 100, collectionMethod = "fixture"))
            val battery = requireNotNull(resets.recordIfRunning("one", "Battery", 2))
            assertEquals(sampleId, battery.afterSampleId)
            assertTrue(battery.id > initial.id)
            assertNull(resets.recordIfRunning("other", "Network", 3))
            assertNull(resets.recordIfRunning("one", "CPU", 3))
            assertNull(resets.recordIfRunning("one", "Battery", 0))
            sessions.finish("one", PerformanceSessionStatus.COMPLETED, 200, null)
            assertNull(resets.recordIfRunning("one", "Battery", 4))
            assertEquals(listOf("Network", "Battery"), resets.getBySession("one").map { it.metric })
            sessions.delete("one")
            assertTrue(resets.getBySession("one").isEmpty())
        } finally { db.close() }
    }
}
