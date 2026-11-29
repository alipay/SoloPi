package com.alipay.pi.testing

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionFileCleanerTest {
    @Test
    fun deletesOnlyExpiredFilesAndEmptyDirectories() {
        val root = Files.createTempDirectory("solopi-retention").toFile()
        try {
            val oldDir = root.resolve("old").apply { mkdirs() }
            val old = oldDir.resolve("old.log").apply {
                writeText("old")
                setLastModified(1_000L)
            }
            val recent = root.resolve("recent.log").apply {
                writeText("recent")
                setLastModified(10_000L)
            }

            val result = RetentionFileCleaner.clean(listOf(root), cutoffMs = 5_000L)

            assertEquals(1, result.removedFiles)
            assertEquals(1, result.retainedFiles)
            assertFalse(old.exists())
            assertFalse(oldDir.exists())
            assertTrue(recent.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
