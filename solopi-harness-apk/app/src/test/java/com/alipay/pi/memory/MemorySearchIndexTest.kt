package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryDao
import com.alipay.pi.data.db.MemoryEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySearchIndexTest {
    private fun memory(id: String, content: String, agent: String = "default", keywords: String = "", updated: Long = 1) =
        MemoryEntity(id = id, topic = id, content = content, keywords = keywords, scope = "user", type = "reference",
            agentId = agent, createdAt = 0, updatedAt = updated)

    @Test fun chineseNaturalLanguageUsesRelatedTermsRatherThanExactSentence() {
        val records = listOf(memory("coffee", "用户喜欢喝咖啡，不加糖", keywords = "咖啡,口味"), memory("travel", "用户喜欢周末去旅游"))
        assertEquals("coffee", MemorySearchIndex.search(records, "帮我想想我喜欢喝什么咖啡", 5).first().id)
        assertEquals("coffee", MemorySearchIndex.search(records, "咖", 5).single().id)
    }

    @Test fun englishKeywordsAndPartialStringsAreSearchableCaseInsensitively() {
        val records = listOf(memory("meal", "Likes tea", keywords = "COFFEE,drinks"), memory("hobby", "Likes cycling"))
        assertEquals("meal", MemorySearchIndex.search(records, "Coffee", 5).single().id)
        assertEquals("meal", MemorySearchIndex.search(records, "cof", 5).single().id)
    }

    @Test fun keywordMatchesRankAboveLessRelevantTextAndLimitIsRespected() {
        val records = listOf(memory("weak", "coffee coffee coffee for guests"), memory("strong", "Prefers coffee", keywords = "coffee"))
        assertEquals("strong", MemorySearchIndex.search(records, "coffee", 1).single().id)
        assertTrue(MemorySearchIndex.search(records, "coffee", 0).isEmpty())
        assertTrue(MemorySearchIndex.search(records, "totally unrelated", 5).isEmpty())
    }

    @Test fun emptyQueryReturnsRecentRecords() {
        val records = listOf(memory("older", "A", updated = 2), memory("newer", "B", updated = 3))
        assertEquals(listOf("newer", "older"), MemorySearchIndex.search(records, "  ", 10).map { it.id })
    }

    @Test fun managerFiltersAgentBeforeRankingAndGlobalSearchIsExplicit() = runBlocking {
        val records = listOf(memory("other", "喜欢喝咖啡", agent = "other"), memory("mine", "喜欢喝咖啡"))
        val dao = FakeDao(records)
        val manager = MemoryManager(dao, testMemoryCodec())
        assertEquals(listOf("mine"), manager.search("咖啡", "default").map { it.id })
        assertEquals(setOf("mine", "other"), manager.searchGlobal("咖啡").map { it.id }.toSet())
        assertEquals(listOf("mine"), manager.search("", "default").map { it.id })
    }

    private class FakeDao(private val records: List<MemoryEntity>) : MemoryDao {
        override suspend fun listAll(agentId: String) = records // Deliberately overbroad to test the manager boundary.
        override suspend fun listAllAgents() = records
        override suspend fun upsert(memory: MemoryEntity) = Unit
        override suspend fun getById(id: String) = records.find { it.id == id }
        override suspend fun search(query: String, agentId: String, maxResults: Int) = error("Legacy FTS path should not be called")
        override suspend fun searchByKeyword(keyword: String, agentId: String, maxResults: Int) = error("Legacy LIKE path should not be called")
        override suspend fun searchGlobal(keyword: String, maxResults: Int) = error("Legacy LIKE path should not be called")
        override suspend fun delete(id: String) = Unit
        override suspend fun deleteForAgent(id: String, agentId: String) = Unit
        override suspend fun deleteByAgent(agentId: String) = Unit
        override suspend fun deleteAll() = Unit
        override suspend fun count() = records.size
        override suspend fun countByAgent(agentId: String) = records.count { it.agentId == agentId }
        override suspend fun findByTopic(agentId: String, topic: String) = records.find { it.agentId == agentId && it.topic == topic }
        override suspend fun getDistinctAgentIds() = records.map { it.agentId }.distinct()
    }
}
