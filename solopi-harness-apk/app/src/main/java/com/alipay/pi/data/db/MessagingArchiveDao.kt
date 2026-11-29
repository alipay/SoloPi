package com.alipay.pi.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "messaging_archive",
    indices = [Index(value = ["eventId"], unique = true), Index(value = ["agentId", "sequence"])]
)
data class MessagingArchiveEntity(
    @PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    val eventId: String,
    val agentId: String,
    val packageName: String,
    val bindingId: String,
    val occurredAt: Long,
    val kind: String,
    val payload: String,
)

@Dao
interface MessagingArchiveDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entry: MessagingArchiveEntity): Long

    @Query("""
        SELECT * FROM messaging_archive WHERE agentId = :agentId AND sequence < :before AND payload != ''
        AND (:packageName IS NULL OR packageName = :packageName)
        AND (:bindingId IS NULL OR bindingId = :bindingId)
        ORDER BY sequence DESC LIMIT :limit
    """)
    suspend fun page(agentId: String, before: Long, packageName: String?, bindingId: String?, limit: Int): List<MessagingArchiveEntity>

    @Query("""
        SELECT * FROM messaging_archive WHERE sequence IN (
            SELECT MAX(sequence) FROM messaging_archive WHERE agentId = :agentId AND payload != '' GROUP BY packageName, bindingId
        ) ORDER BY sequence DESC
    """)
    suspend fun contacts(agentId: String): List<MessagingArchiveEntity>

    @Query("SELECT COUNT(*) FROM messaging_archive WHERE agentId = :agentId AND payload != ''")
    fun observeCount(agentId: String): Flow<Int>

    // Retain the event ID so notification updates cannot recreate a deleted message.
    @Query("UPDATE messaging_archive SET payload = '' WHERE agentId = :agentId AND sequence = :sequence AND payload != ''")
    suspend fun delete(agentId: String, sequence: Long): Int
}
