package com.alipay.pi.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    suspend fun getAll(): List<ConversationEntity>

    /**
     * Observe all conversations that have at least one message,
     * joined with the last message's content, role, and timestamp.
     * Conversations without messages are excluded.
     * Sorted by updatedAt DESC (newest first).
     */
    @Query("""
        SELECT c.id, c.title, c.modelId, c.modelName, c.createdAt, c.updatedAt,
               m.content AS lastMessageContent,
               m.role AS lastMessageRole,
               m.timestamp AS lastMessageTimestamp
        FROM conversations c
        INNER JOIN messages m ON m.id = (
            SELECT m2.id FROM messages m2
            WHERE m2.conversationId = c.id
            ORDER BY m2.timestamp DESC
            LIMIT 1
        )
        ORDER BY c.updatedAt DESC
    """)
    fun observeAllWithLastMessage(): Flow<List<ConversationWithLastMessage>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun getById(id: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE conversations SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateTitle(id: String, title: String, updatedAt: Long = System.currentTimeMillis())

    /**
     * Delete a conversation only if it has no messages.
     * Used to clean up empty conversations that should not appear in the list.
     * Returns the number of rows deleted.
     */
    @Query("""
        DELETE FROM conversations
        WHERE id = :id
        AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.conversationId = :id)
    """)
    suspend fun deleteIfEmpty(id: String): Int
}