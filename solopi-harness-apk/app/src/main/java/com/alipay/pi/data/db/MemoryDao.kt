package com.alipay.pi.data.db

import androidx.room.*

@Dao
interface MemoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(memory: MemoryEntity)

    @Transaction
    suspend fun approveRevision(approved: MemoryEntity, replacesId: String) {
        upsert(approved)
        deleteForAgent(replacesId, approved.agentId)
    }

    @Query("SELECT * FROM memories WHERE agentId = :agentId ORDER BY updatedAt DESC")
    suspend fun listAll(agentId: String): List<MemoryEntity>

    @Query("SELECT * FROM memories ORDER BY updatedAt DESC")
    suspend fun listAllAgents(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE id = :id")
    suspend fun getById(id: String): MemoryEntity?

    @Query("SELECT memories.* FROM memories JOIN memories_fts ON memories.rowid = memories_fts.rowid WHERE memories_fts MATCH :query AND memories.agentId = :agentId LIMIT :maxResults")
    suspend fun search(query: String, agentId: String, maxResults: Int): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE agentId = :agentId AND (content LIKE '%' || :keyword || '%' OR keywords LIKE '%' || :keyword || '%') LIMIT :maxResults")
    suspend fun searchByKeyword(keyword: String, agentId: String, maxResults: Int): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE content LIKE '%' || :keyword || '%' OR keywords LIKE '%' || :keyword || '%' ORDER BY updatedAt DESC LIMIT :maxResults")
    suspend fun searchGlobal(keyword: String, maxResults: Int): List<MemoryEntity>

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM memories WHERE id = :id AND agentId = :agentId")
    suspend fun deleteForAgent(id: String, agentId: String)

    @Query("DELETE FROM memories WHERE agentId = :agentId")
    suspend fun deleteByAgent(agentId: String)

    @Query("DELETE FROM memories")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM memories")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM memories WHERE agentId = :agentId")
    suspend fun countByAgent(agentId: String): Int

    @Query("SELECT * FROM memories WHERE agentId = :agentId AND topic = :topic LIMIT 1")
    suspend fun findByTopic(agentId: String, topic: String): MemoryEntity?

    @Query("SELECT DISTINCT agentId FROM memories ORDER BY agentId")
    suspend fun getDistinctAgentIds(): List<String>
}
