package com.alipay.pi.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import java.util.UUID

object PerformanceSessionStatus {
    const val RUNNING = "running"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val INTERRUPTED = "interrupted"
}

@Entity(
    tableName = "performance_sessions",
    indices = [Index("targetPackage"), Index("startedAt")]
)
data class PerformanceSessionEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val name: String,
    val targetPackage: String,
    val status: String = PerformanceSessionStatus.RUNNING,
    val sampleIntervalMs: Long,
    val selectedItems: String? = null,
    val workflowMode: String? = null,
    val responseTrackingAvailableAtStart: Boolean = false,
    val sampleCount: Int = 0,
    val startedAt: Long = System.currentTimeMillis(),
    val endedAt: Long? = null,
    val errorMsg: String? = null
)

@Entity(
    tableName = "performance_samples",
    foreignKeys = [
        ForeignKey(
            entity = PerformanceSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId"), Index(value = ["sessionId", "timestampMs"])]
)
data class PerformanceSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: String,
    val timestampMs: Long,
    val appPssMb: Float? = null,
    val appPrivateDirtyMb: Float? = null,
    val processVmSizeMb: Float? = null,
    val processVmRssMb: Float? = null,
    val processThreadCount: Int? = null,
    val totalMemMb: Long? = null,
    val availMemMb: Long? = null,
    val appCpuPercent: Float? = null,
    val totalCpuPercent: Float? = null,
    val fps: Int? = null,
    val jankyFrames: Int? = null,
    val totalFrames: Int? = null,
    val windowJankyFrames: Int? = null,
    val windowMaxFrameMs: Float? = null,
    val windowJankPercent: Float? = null,
    val frameSampledAtMs: Long? = null,
    val frameActivity: String? = null,
    val legacyFpsEstimate: Int? = null,
    val legacyJankyFrames: Int? = null,
    val legacyMaxFrameMs: Int? = null,
    val legacyJankPercent: Float? = null,
    val processesJson: String? = null,
    val rxSpeedKbS: Float? = null,
    val txSpeedKbS: Float? = null,
    val deviceRxBytes: Long? = null,
    val deviceTxBytes: Long? = null,
    val appUidRxBytes: Long? = null,
    val appUidTxBytes: Long? = null,
    val appUidTrafficSampledAtMs: Long? = null,
    val appUidTrafficPartial: Boolean? = null,
    val appUidTrafficSource: String? = null,
    val appUidRxSpeedKbS: Float? = null,
    val appUidTxSpeedKbS: Float? = null,
    val batteryCurrentMa: Float? = null,
    val batteryVoltageMv: Int? = null,
    val batteryPowerMw: Float? = null,
    val batteryTemperatureC: Float? = null,
    val cpuTemperatureC: Float? = null,
    val collectionMethod: String,
    val metricKey: String? = null
)

@Dao
interface PerformanceSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: PerformanceSessionEntity)

    @Query("SELECT * FROM performance_sessions ORDER BY startedAt DESC")
    fun observeAll(): Flow<List<PerformanceSessionEntity>>

    @Query("SELECT * FROM performance_sessions ORDER BY startedAt DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<PerformanceSessionEntity>

    @Query("SELECT COUNT(*) FROM performance_sessions")
    suspend fun countHistory(): Int

    @Query("SELECT id FROM performance_sessions")
    suspend fun getHistoryIds(): List<String>

    @Query("SELECT * FROM performance_sessions WHERE id = :id")
    suspend fun getById(id: String): PerformanceSessionEntity?

    @Query("SELECT * FROM performance_sessions WHERE status = 'running' ORDER BY startedAt DESC LIMIT 1")
    suspend fun getRunning(): PerformanceSessionEntity?

    @Query("SELECT * FROM performance_sessions WHERE workflowMode IS NOT NULL ORDER BY startedAt DESC LIMIT 1")
    suspend fun getLatestWorkflow(): PerformanceSessionEntity?

    @Query(
        "UPDATE performance_sessions SET status = :status, endedAt = :endedAt, errorMsg = :errorMsg, " +
            "sampleCount = (SELECT COUNT(*) FROM performance_samples WHERE sessionId = :id) WHERE id = :id"
    )
    suspend fun finish(id: String, status: String, endedAt: Long, errorMsg: String?)

    @Query("UPDATE performance_sessions SET sampleCount = (SELECT COUNT(*) FROM performance_samples WHERE sessionId = :id) WHERE id = :id")
    suspend fun refreshSampleCount(id: String)

    @Query("UPDATE performance_sessions SET status = 'interrupted', endedAt = :endedAt, errorMsg = :reason WHERE status = 'running'")
    suspend fun markRunningInterrupted(endedAt: Long, reason: String)

    @Query("DELETE FROM performance_sessions WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM performance_sessions WHERE id = :id AND status != 'running' " +
        "AND NOT EXISTS (SELECT 1 FROM performance_sessions WHERE status = 'running')")
    suspend fun deleteHistoryIfIdle(id: String): Int
}

@Dao
interface PerformanceSampleDao {
    @Insert
    suspend fun insert(sample: PerformanceSampleEntity)

    @Query("SELECT * FROM performance_samples WHERE sessionId = :sessionId ORDER BY timestampMs ASC, id ASC")
    fun observeBySession(sessionId: String): Flow<List<PerformanceSampleEntity>>

    @Query("SELECT * FROM performance_samples WHERE sessionId = :sessionId ORDER BY timestampMs ASC, id ASC")
    suspend fun getBySession(sessionId: String): List<PerformanceSampleEntity>

    @Query("SELECT * FROM performance_samples WHERE sessionId = :sessionId ORDER BY timestampMs ASC, id ASC LIMIT :limit")
    suspend fun getHistoryBySession(sessionId: String, limit: Int): List<PerformanceSampleEntity>

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(processesJson AS BLOB))), 0) FROM performance_samples WHERE sessionId = :sessionId")
    suspend fun historyProcessTextBytes(sessionId: String): Long

    @Query("SELECT * FROM performance_samples WHERE sessionId = :sessionId ORDER BY timestampMs DESC, id DESC LIMIT 1")
    suspend fun getLatest(sessionId: String): PerformanceSampleEntity?

    @Query("SELECT * FROM performance_samples WHERE sessionId = :sessionId AND metricKey = :metricKey ORDER BY timestampMs DESC, id DESC LIMIT 1")
    suspend fun getLatestMetric(sessionId: String, metricKey: String): PerformanceSampleEntity?

    @Query("UPDATE performance_sessions SET sampleCount = (SELECT COUNT(*) FROM performance_samples WHERE sessionId = :sessionId) WHERE id = :sessionId")
    suspend fun refreshSessionSampleCount(sessionId: String)

    @Transaction
    suspend fun insertAndRefreshCount(sample: PerformanceSampleEntity) {
        insert(sample)
        refreshSessionSampleCount(sample.sessionId)
    }
}
