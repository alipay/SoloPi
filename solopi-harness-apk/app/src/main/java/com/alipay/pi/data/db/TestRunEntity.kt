package com.alipay.pi.data.db

import androidx.room.*
import com.alipay.pi.data.model.PostProcessStatus
import java.util.UUID

/**
 * Aggregates one or more [TestCaseEntity]s × N iterations into a single test run (压测 /
 * 多用例合并报告). Each iteration produces a [TestReportEntity] tagged with this run's id and an
 * iterationIndex; the run stores the aggregated status, per-iteration counts, and run-level
 * performance/logcat summaries.
 *
 * `aggregatePerfJson` holds a serialized [com.alipay.pi.data.model.AggregatePerf] (mean/peak across
 * iterations); `aggregateLogcatJson` holds a merged [com.alipay.pi.data.model.LogcatAnalysis].
 */
@Entity(tableName = "test_runs")
data class TestRunEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val name: String,
    val intent: String = "",
    val status: String,                    // TestStatus
    val totalCases: Int = 0,
    val totalIterations: Int = 0,          // iterations per case
    val passedIterations: Int = 0,
    val failedIterations: Int = 0,
    val durationMs: Long = 0L,
    val aggregatePerfJson: String = "{}",  // AggregatePerf serialized via Gson
    val aggregateLogcatJson: String? = null,// merged LogcatAnalysis serialized via Gson
    val aggregateLogcatPath: String? = null,// path to the merged logcat file
    val logcatSummary: String? = null,     // AI-generated summary from A2A LogcatAnalyzer
    @ColumnInfo(defaultValue = "'completed'")
    val postProcessStatus: String = PostProcessStatus.PENDING,
    val postProcessUpdatedAt: Long? = null,
    val errorMsg: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Dao
interface TestRunDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(run: TestRunEntity)

    @Query("SELECT * FROM test_runs ORDER BY createdAt DESC")
    suspend fun getAll(): List<TestRunEntity>

    @Query("SELECT * FROM test_runs ORDER BY createdAt DESC, id DESC LIMIT :limit")
    suspend fun getHistory(limit: Int): List<TestRunEntity>

    @Query("SELECT COUNT(*) FROM test_runs")
    suspend fun countHistory(): Int

    @Query("SELECT id FROM test_runs")
    suspend fun getHistoryIds(): List<String>

    @Query("SELECT * FROM test_runs ORDER BY createdAt DESC")
    fun observeAll(): kotlinx.coroutines.flow.Flow<List<TestRunEntity>>

    @Query("SELECT * FROM test_runs WHERE id = :id")
    suspend fun getById(id: String): TestRunEntity?

    @Query("DELETE FROM test_runs WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE test_runs SET logcatSummary = :summary WHERE id = :id")
    suspend fun updateLogcatSummary(id: String, summary: String?)

    @Query("UPDATE test_runs SET postProcessStatus = :status, postProcessUpdatedAt = :updatedAt WHERE id = :id")
    suspend fun updatePostProcessStatus(id: String, status: String, updatedAt: Long)
}
