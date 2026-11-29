package com.alipay.pi.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.testing.EvidenceStorage
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TestRunPerformanceAggregateInstrumentedTest {
    @Test
    fun oldRunSummaryIsRecomputedFromItsRetainedSamples() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repository = TestRepository(database.testCaseDao(), database.testReportDao(), database.testRunDao(), Gson(), EvidenceStorage(context.filesDir))
            database.testRunDao().upsert(TestRunEntity(id = "run", name = "old", status = "passed", aggregatePerfJson = """{"sampleCount":2,"jankyFramesTotal":203,"fpsMean":55.0}"""))
            database.testReportDao().upsert(TestReportEntity(id = "report", caseId = "case", caseName = "case", status = "passed", runId = "run", performanceJson = """[{"timestampMs":1,"jankyFrames":100,"totalFrames":500},{"timestampMs":2,"jankyFrames":103,"totalFrames":510}]"""))

            val aggregate = repository.getRun("run")!!.aggregatePerf!!
            assertEquals(3L, aggregate.jankyFramesTotal)
            assertEquals(55f, aggregate.fpsMean!!, 0.01f)

            database.testReportDao().upsert(TestReportEntity(id = "report", caseId = "case", caseName = "case", status = "passed", runId = "run", performanceJson = "[]"))
            assertNull(repository.getRun("run")!!.aggregatePerf!!.jankyFramesTotal)
        } finally {
            database.close()
        }
    }
}
