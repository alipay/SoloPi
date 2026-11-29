package com.alipay.pi.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import com.alipay.pi.testing.PerformanceMetrics
import kotlinx.coroutines.flow.Flow

/** Reset boundary after the last committed sample; sample IDs provide a stable order. */
@Entity(
    tableName = "performance_reset_events",
    foreignKeys = [ForeignKey(entity = PerformanceSessionEntity::class, parentColumns = ["id"],
        childColumns = ["sessionId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("sessionId")]
)
data class PerformanceResetEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val metric: String,
    val afterSampleId: Long,
    val requestedAtMs: Long
)

@Dao
interface PerformanceResetEventDao {
    @Insert
    suspend fun insert(event: PerformanceResetEventEntity): Long

    @Query("SELECT * FROM performance_reset_events WHERE sessionId = :sessionId ORDER BY afterSampleId, id")
    suspend fun getBySession(sessionId: String): List<PerformanceResetEventEntity>

    @Query("SELECT * FROM performance_reset_events WHERE sessionId = :sessionId ORDER BY afterSampleId, id")
    fun observeBySession(sessionId: String): Flow<List<PerformanceResetEventEntity>>

    @Query("SELECT * FROM performance_sessions WHERE id = :sessionId AND status = 'running'")
    suspend fun runningSession(sessionId: String): PerformanceSessionEntity?

    @Query("SELECT COALESCE(MAX(id), 0) FROM performance_samples WHERE sessionId = :sessionId")
    suspend fun latestSampleId(sessionId: String): Long

    @Query("SELECT COUNT(*) FROM performance_reset_events WHERE sessionId = :sessionId")
    suspend fun countBySession(sessionId: String): Int

    /** Insert in the same database transaction as the sample boundary and running-state check. */
    @Transaction
    suspend fun recordIfRunning(sessionId: String, metric: String, requestedAtMs: Long): PerformanceResetEventEntity? {
        if (metric !in setOf("Network", "Battery") || requestedAtMs <= 0) return null
        val session = runningSession(sessionId) ?: return null
        val selected = runCatching { PerformanceMetrics.parse(session.selectedItems) }.getOrNull() ?: return null
        if (metric !in selected || countBySession(sessionId) >= 1_000) return null
        val event = PerformanceResetEventEntity(sessionId = sessionId, metric = metric,
            afterSampleId = latestSampleId(sessionId), requestedAtMs = requestedAtMs)
        return event.copy(id = insert(event))
    }
}
