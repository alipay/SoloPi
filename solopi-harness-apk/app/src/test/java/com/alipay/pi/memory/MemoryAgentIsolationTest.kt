package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryDao
import com.alipay.pi.data.db.MemoryEntity
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.MemoryDeleteSkill
import com.alipay.pi.skill.builtin.MemorySearchSkill
import com.alipay.pi.skill.builtin.MemoryUpsertSkill
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryAgentIsolationTest {
    @Test
    fun scopedToolsIgnoreUntrustedAgentIdAndRemainIsolated() = runBlocking {
        val manager = MemoryManager(FakeMemoryDao(), testMemoryCodec())
        val save = MemoryUpsertSkill(manager)
        val search = MemorySearchSkill(manager)
        listOf("agent-a", "agent-b").map { agentId ->
            async {
                val quote = "Remember my project is $agentId"
                withContext(MemoryAgentContext(agentId) + turn(agentId, quote)) {
                    val result = save.execute(call("memory_upsert", """{"topic":"project","content":"$agentId","quote":"$quote","kind":"fact","agent_id":"other"}"""))
                    assertFalse(result.isError)
                }
            }
        }.awaitAll()

        val a = withContext(MemoryAgentContext("agent-a")) {
            search.execute(call("memory_search", """{"query":"agent","agent_id":"agent-b"}"""))
        }
        assertTrue(a.content.contains("agent-a"))
        assertFalse(a.content.contains("agent-b"))
        assertTrue(manager.listAll("other").isEmpty())
        assertEquals("agent-b", manager.listAll("agent-b").single().content)
    }

    @Test
    fun deletionRequiresAGroundedTargetInTheCurrentAgent() = runBlocking {
        val manager = MemoryManager(FakeMemoryDao(), testMemoryCodec())
        val delete = MemoryDeleteSkill(manager)
        manager.upsert("legacy", "old")
        manager.upsert("project", "red project", agentId = "agent-a")
        manager.upsert("project", "red project", agentId = "agent-b")
        val quote = "Forget the red project"
        withContext(MemoryAgentContext("agent-a") + turn("agent-a", quote)) {
            val ungrounded = delete.execute(call("memory_delete", """{"topic":"project","quote":"Forget the blue project"}"""))
            assertTrue(ungrounded.isError)
            val result = delete.execute(call("memory_delete", """{"topic":"project","quote":"$quote","agent_id":"agent-b"}"""))
            assertFalse(result.isError)
        }
        assertTrue(manager.listAll("agent-a").isEmpty())
        assertEquals("red project", manager.listAll("agent-b").single().content)
        assertEquals("old", manager.listAll("default").single().content)
        val recalled = withContext(MemoryAgentContext("agent-a", includeSharedLegacy = true)) {
            MemorySearchSkill(manager).execute(call("memory_search", """{"query":"old"}"""))
        }
        assertTrue(recalled.content.contains("shared legacy"))
        val background = withContext(MemoryAgentContext("agent-a")) {
            MemorySearchSkill(manager).execute(call("memory_search", """{"query":"old"}"""))
        }
        assertFalse(background.content.contains("shared legacy"))
    }

    @Test
    fun ownMemoryTakesPrecedenceOverSharedMemoryWithSameTopic() = runBlocking {
        val manager = MemoryManager(FakeMemoryDao(), testMemoryCodec())
        manager.upsert("language", "English", agentId = "default")
        manager.upsert("language", "Chinese", agentId = "agent-a")
        val result = manager.searchWithShared("", "agent-a")
        assertEquals(listOf("Chinese"), result.map { it.content })
        assertTrue(manager.searchWithShared("English", "agent-a").isEmpty())
    }

    @Test
    fun nestedAndConcurrentContextsRestoreTheirOwnOwner() = runBlocking {
        val results = listOf("a", "b").map { id ->
            async {
                withContext(MemoryAgentContext(id)) {
                    val before = currentMemoryAgentId()
                    val nested = withContext(MemoryAgentContext("nested")) { currentMemoryAgentId() }
                    listOf(before, nested, currentMemoryAgentId())
                }
            }
        }.awaitAll()
        assertEquals(listOf(listOf("a", "nested", "a"), listOf("b", "nested", "b")), results)
        assertEquals("default", currentMemoryAgentId())
    }

    @Test
    fun pendingProcedureAndItsRevisionNeverReachRecallBeforeApproval() = runBlocking {
        val manager = MemoryManager(FakeMemoryDao(), testMemoryCodec())
        val source = com.alipay.pi.data.db.MemorySource("以后导出先脱敏再压缩", "chat-a")
        val proposal = requireNotNull(manager.saveFromChat("a", "export", "导出先脱敏再压缩", "导出", "procedure", "project", source) { true })
        assertTrue(proposal.latest.pending)
        assertTrue(manager.search("", "a").isEmpty())
        assertTrue(manager.approve(proposal.latest.id, proposal.latest.updatedAt))
        val previous = manager.listAll("a").single()
        val revised = requireNotNull(manager.saveFromChat("a", "export", "导出先脱敏再存档", "导出", "procedure", "project",
            source.copy(quote = "以后导出先脱敏再存档"), expected = previous) { true })
        assertEquals(listOf("导出先脱敏再压缩"), manager.search("", "a").map { it.content })
        assertFalse(manager.chatContext("导出", "a").contains("存档"))
        assertTrue(manager.approve(revised.latest.id, revised.latest.updatedAt))
        assertEquals(listOf("导出先脱敏再存档"), manager.search("", "a").map { it.content })
        assertFalse(manager.undo(revised))
    }

    @Test
    fun staleUndoFailsAndLearnedDefaultStaysPrivate() = runBlocking {
        val manager = MemoryManager(FakeMemoryDao(), testMemoryCodec())
        val source = com.alipay.pi.data.db.MemorySource("记住我外卖不要香菜", "chat-a")
        val added = requireNotNull(manager.saveFromChat("default", "takeout", "外卖不要香菜", "外卖", "preference", "user", source) { true })
        assertTrue(manager.searchWithShared("", "another-agent").isEmpty())
        val changed = added.latest.copy(content = "外卖要香菜")
        assertTrue(manager.update(changed))
        assertFalse(manager.undo(added))
        assertEquals("外卖要香菜", manager.listAll("default").single().content)
        val forgotten = requireNotNull(manager.forgetFromChat(manager.listAll("default").single()) { true })
        assertTrue(manager.undo(forgotten))
        val forgottenAgain = requireNotNull(manager.forgetFromChat(manager.listAll("default").single()) { true })
        manager.deleteAll()
        assertFalse(manager.undo(forgottenAgain))
    }

    @Test
    fun untrustedAndDisabledTurnsCannotWriteMemory() = runBlocking {
        val manager = MemoryManager(FakeMemoryDao(), testMemoryCodec())
        val save = MemoryUpsertSkill(manager)
        val quote = "Remember that my test project is Pluto"
        val write = call("memory_upsert", """{"topic":"project","content":"Pluto","quote":"$quote","kind":"fact"}""")
        assertTrue(save.execute(write).isError)
        withContext(ChatMemoryTurn(quote, "chat-a", "a", true) { false }) {
            assertTrue(save.execute(write).isError)
        }
        assertTrue(manager.listAllAgents().isEmpty())
    }

    private fun turn(agentId: String, quote: String) = ChatMemoryTurn(quote, "chat-a", agentId, true) { true }

    private fun call(name: String, arguments: String) =
        ToolCall("test", name, JsonParser.parseString(arguments).asJsonObject)

    private class FakeMemoryDao : MemoryDao {
        private val memories = mutableListOf<MemoryEntity>()

        override suspend fun upsert(memory: MemoryEntity) = synchronized(memories) {
            memories.removeAll { it.id == memory.id }
            memories.add(memory)
            Unit
        }
        override suspend fun listAll(agentId: String): List<MemoryEntity> = synchronized(memories) {
            memories.filter { it.agentId == agentId }
        }
        override suspend fun listAllAgents(): List<MemoryEntity> = synchronized(memories) { memories.toList() }
        override suspend fun getById(id: String): MemoryEntity? = synchronized(memories) { memories.find { it.id == id } }
        override suspend fun search(query: String, agentId: String, maxResults: Int): List<MemoryEntity> =
            searchByKeyword(query, agentId, maxResults)
        override suspend fun searchByKeyword(keyword: String, agentId: String, maxResults: Int): List<MemoryEntity> =
            listAll(agentId).filter { keyword in it.content || keyword in it.keywords }.take(maxResults)
        override suspend fun searchGlobal(keyword: String, maxResults: Int): List<MemoryEntity> =
            listAllAgents().filter { keyword in it.content || keyword in it.keywords }.take(maxResults)
        override suspend fun delete(id: String) { synchronized(memories) { memories.removeAll { it.id == id } } }
        override suspend fun deleteForAgent(id: String, agentId: String) {
            synchronized(memories) { memories.removeAll { it.id == id && it.agentId == agentId } }
        }
        override suspend fun deleteByAgent(agentId: String) { synchronized(memories) { memories.removeAll { it.agentId == agentId } } }
        override suspend fun deleteAll() { synchronized(memories) { memories.clear() } }
        override suspend fun count(): Int = listAllAgents().size
        override suspend fun countByAgent(agentId: String): Int = listAll(agentId).size
        override suspend fun findByTopic(agentId: String, topic: String): MemoryEntity? = listAll(agentId).find { it.topic == topic }
        override suspend fun getDistinctAgentIds(): List<String> = listAllAgents().map { it.agentId }.distinct()
    }
}
