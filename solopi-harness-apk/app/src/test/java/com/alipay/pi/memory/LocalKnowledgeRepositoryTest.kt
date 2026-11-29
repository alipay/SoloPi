package com.alipay.pi.memory

import com.google.gson.Gson
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalKnowledgeRepositoryTest {
    @Test
    fun documentsAndSearchAreIsolatedByAgent() = runBlocking {
        val repository = LocalKnowledgeRepository(FakeStorage(), Gson())
        val a = repository.importText("a", "handbook.md", "Android 权限申请和通知设置")
        val b = repository.importText("b", "notes.txt", "Android 设备权限申请流程")
        assertEquals(listOf(a.id), repository.list("a").map { it.id })
        assertEquals(listOf(a.id), repository.search("a", "权限申请").map { it.documentId })
        assertFalse(repository.delete("a", b.id))
        assertTrue(repository.delete("a", a.id))
        assertEquals(listOf(b.id), repository.list("b").map { it.id })
        assertTrue(repository.search("a", "权限申请").isEmpty())
    }

    @Test
    fun concurrentImportsDoNotLoseDocuments() = runBlocking {
        val repository = LocalKnowledgeRepository(FakeStorage(), Gson())
        (0 until 20).map { index ->
            async { repository.importText("agent", "$index.txt", "document $index") }
        }.awaitAll()
        assertEquals(20, repository.list("agent").size)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { repository.importText("agent", "overflow.md", "document") }
        }
        Unit
    }

    @Test
    fun corruptOrUnreadableStoreIsNeverOverwritten() = runBlocking {
        val storage = FakeStorage("not json".toByteArray())
        val repository = LocalKnowledgeRepository(storage, Gson())
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.importText("a", "valid.md", "data") }
        }
        assertEquals("not json", storage.bytes!!.toString(Charsets.UTF_8))
        storage.readFailure = true
        assertThrows(IOException::class.java) {
            runBlocking { repository.importText("a", "valid.md", "data") }
        }
        assertEquals(0, storage.writes)
    }

    @Test
    fun rejectsInvalidDocumentsAndEnforcesUtf8ByteLimit() = runBlocking {
        val repository = LocalKnowledgeRepository(FakeStorage(), Gson())
        listOf("../../a.md", "a.pdf", "a\u0000.md").forEach { file ->
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { repository.importText("a", file, "content") }
            }
        }
        listOf("", "foo\u0000bar", "\uD800", "中".repeat(90_000)).forEach { text ->
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { repository.importText("a", "a.txt", text) }
            }
        }
        assertTrue(repository.list("a").isEmpty())
    }

    @Test
    fun searchUsesBoundedChunksAndHonorsLimits() = runBlocking {
        val repository = LocalKnowledgeRepository(FakeStorage(), Gson())
        val content = "引言".repeat(650) + "特别标识查询点" + "结尾".repeat(650)
        val document = repository.importText("a", "manual.md", content)
        val matches = repository.search("a", "特别标识查询点", 1)
        assertEquals(1, matches.size)
        assertEquals(document.id, matches.single().documentId)
        assertTrue(matches.single().excerpt.contains("特别标识查询点"))
        assertTrue(matches.single().excerpt.length <= 1200)
        assertTrue(repository.search("a", "").isEmpty())
        assertThrows(IllegalArgumentException::class.java) { runBlocking { repository.search("a", "x", 11) } }
        Unit
    }

    private class FakeStorage(var bytes: ByteArray? = null) : KnowledgeStorage {
        var readFailure = false
        var writes = 0

        override fun read(): ByteArray? {
            if (readFailure) throw IOException("unreadable")
            return bytes?.copyOf()
        }

        override fun write(bytes: ByteArray) {
            this.bytes = bytes.copyOf()
            writes++
        }
    }
}
