package com.alipay.pi.data.db

import androidx.room.*
import java.util.UUID

@Entity(
    tableName = "test_reports",
    indices = [Index("caseId"), Index("runId")]
)
data class TestReportEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val caseId: String,
    val caseName: String,                  // denormalized snapshot for list display
    val status: String,                    // TestStatus
    val totalSteps: Int = 0,
    val passedSteps: Int = 0,
    val failedSteps: Int = 0,
    val durationMs: Long = 0L,
    val stepsResultJson: String = "[]",    // List<TestStepResult> serialized via Gson
    val performanceJson: String = "[]",    // List<PerformanceSnapshot> serialized via Gson
    val logcatPath: String? = null,        // absolute path to the logcat file
    val logcatAnalysisJson: String? = null,// LogcatAnalysis serialized via Gson
    val logcatSummary: String? = null,     // AI-generated summary from A2A LogcatAnalyzer
    val evidenceManifestPath: String? = null, // report-level screenshot/UI-tree/logcat index
    val errorMsg: String? = null,
    /** Groups this report under a TestRunEntity (压测/多用例合并). Null only for legacy rows. */
    val runId: String? = null,
    /** 0-based iteration of this case within its run. 0 for single (non-压测) runs. */
    val iterationIndex: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val plannedStepsJson: String? = null,
    val controlFlowTraceJson: String? = null,
    val deviceSnapshotJson: String? = null,
    val attemptTraceJson: String? = null
)

@Dao
interface TestReportDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(report: TestReportEntity)

    @Query("SELECT * FROM test_reports ORDER BY createdAt DESC")
    suspend fun getAll(): List<TestReportEntity>

    @Query("SELECT * FROM test_reports WHERE runId IS NULL OR NOT EXISTS " +
        "(SELECT 1 FROM test_runs WHERE test_runs.id = test_reports.runId) ORDER BY createdAt DESC, id DESC LIMIT :limit")
    suspend fun getUnassociatedHistory(limit: Int): List<TestReportEntity>

    @Query("SELECT COUNT(*) FROM test_reports WHERE runId IS NULL OR NOT EXISTS " +
        "(SELECT 1 FROM test_runs WHERE test_runs.id = test_reports.runId)")
    suspend fun countUnassociatedHistory(): Int

    @Query("SELECT id FROM test_reports WHERE runId IS NULL OR NOT EXISTS " +
        "(SELECT 1 FROM test_runs WHERE test_runs.id = test_reports.runId)")
    suspend fun getUnassociatedHistoryIds(): List<String>

    @Query("SELECT * FROM test_reports WHERE runId = :runId ORDER BY iterationIndex ASC, createdAt ASC, id ASC LIMIT :limit")
    suspend fun getHistoryByRun(runId: String, limit: Int): List<TestReportEntity>

    @Query("SELECT COUNT(*) FROM test_reports WHERE runId = :runId")
    suspend fun countByRun(runId: String): Int

    @Query("SELECT * FROM test_reports ORDER BY createdAt DESC")
    fun observeAll(): kotlinx.coroutines.flow.Flow<List<TestReportEntity>>

    @Query("SELECT * FROM test_reports WHERE caseId = :caseId ORDER BY createdAt DESC")
    suspend fun getByCase(caseId: String): List<TestReportEntity>

    @Query("SELECT * FROM test_reports WHERE runId = :runId ORDER BY iterationIndex ASC, createdAt ASC")
    suspend fun getByRun(runId: String): List<TestReportEntity>

    @Query("SELECT * FROM test_reports WHERE id = :id")
    suspend fun getById(id: String): TestReportEntity?

    @Query("DELETE FROM test_reports WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM test_reports WHERE caseId = :caseId")
    suspend fun deleteByCase(caseId: String)

    @Query("DELETE FROM test_reports WHERE runId = :runId")
    suspend fun deleteByRun(runId: String)

    @Query("UPDATE test_reports SET logcatSummary = :summary WHERE id = :id")
    suspend fun updateLogcatSummary(id: String, summary: String?)
}
