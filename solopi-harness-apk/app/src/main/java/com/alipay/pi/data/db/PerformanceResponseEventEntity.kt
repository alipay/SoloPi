package com.alipay.pi.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "performance_response_events",
    foreignKeys = [
        ForeignKey(
            entity = PerformanceSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("sessionId"), Index(value = ["sessionId", "clickedAtMs"])]
)
data class PerformanceResponseEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: String,
    val clickedAtMs: Long,
    val sourceLabel: String? = null,
    val responseTimeMs: Long,
    val refreshTimeMs: Long,
    val changeEventCount: Int
)

@Dao
interface PerformanceResponseEventDao {
    @Insert
    suspend fun insertAll(events: List<PerformanceResponseEventEntity>)

    @Query(
        "SELECT * FROM performance_response_events " +
            "WHERE sessionId = :sessionId ORDER BY clickedAtMs ASC, id ASC"
    )
    fun observeBySession(sessionId: String): Flow<List<PerformanceResponseEventEntity>>

    @Query(
        "SELECT * FROM performance_response_events " +
            "WHERE sessionId = :sessionId ORDER BY clickedAtMs ASC, id ASC"
    )
    suspend fun getBySession(sessionId: String): List<PerformanceResponseEventEntity>

    @Query("SELECT * FROM performance_response_events WHERE sessionId = :sessionId ORDER BY clickedAtMs ASC, id ASC LIMIT :limit")
    suspend fun getHistoryBySession(sessionId: String, limit: Int): List<PerformanceResponseEventEntity>

    @Query("SELECT COALESCE(SUM(LENGTH(CAST(sourceLabel AS BLOB))), 0) FROM performance_response_events WHERE sessionId = :sessionId")
    suspend fun historySourceTextBytes(sessionId: String): Long

    @Query(
        "SELECT * FROM performance_response_events " +
            "WHERE sessionId = :sessionId ORDER BY clickedAtMs DESC, id DESC LIMIT 1"
    )
    suspend fun getLatest(sessionId: String): PerformanceResponseEventEntity?
}
