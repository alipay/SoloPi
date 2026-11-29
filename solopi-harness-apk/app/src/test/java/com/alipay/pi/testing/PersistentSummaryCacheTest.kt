package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class PersistentSummaryCacheTest {

    @Test
    fun `persists entries across store instances`() {
        val dir = Files.createTempDirectory("post-process-cache").toFile()
        try {
            val file = dir.resolve("cache.json")
            PersistentSummaryCache(file).put("hash-1", "summary")

            assertEquals("summary", PersistentSummaryCache(file).get("hash-1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `evicts oldest entry at capacity`() {
        val dir = Files.createTempDirectory("post-process-cache").toFile()
        try {
            val store = PersistentSummaryCache(dir.resolve("cache.json"), maxEntries = 2)
            store.put("a", "one")
            store.put("b", "two")
            store.put("c", "three")

            assertNull(store.get("a"))
            assertEquals("two", store.get("b"))
            assertEquals("three", store.get("c"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
