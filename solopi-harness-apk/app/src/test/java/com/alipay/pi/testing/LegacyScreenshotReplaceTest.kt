package com.alipay.pi.testing

import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyScreenshotReplaceTest {
    @Test fun backupPublicationDoesNotOverwriteExistingFile() {
        val dir = kotlin.io.path.createTempDirectory("screenshot-publish").toFile()
        try {
            val partial = File(dir, "image.partial").apply { writeText("new") }
            val existing = File(dir, "image.png").apply { writeText("existing") }
            assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
                LegacyScreenshotStorage.publishBackup(partial, existing)
            }
            assertEquals("existing", existing.readText())
            assertEquals("new", partial.readText())
        } finally { dir.deleteRecursively() }
    }
    @Test fun backupRejectsInputThatMakesNoProgress() {
        val input = object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = 0
        }
        assertThrows(IllegalStateException::class.java) {
            LegacyScreenshotStorage.copyBounded(input, java.io.ByteArrayOutputStream())
        }
    }
    @Test fun legacyDirectoriesRejectSymbolicLinks() {
        val dir = kotlin.io.path.createTempDirectory("screenshot-dir").toFile()
        try {
            val base = File(dir, "solopi")
            val root = File(base, "screenshots")
            val other = File(dir, "other").apply { mkdir() }
            java.nio.file.Files.createSymbolicLink(base.toPath(), other.toPath())
            assertEquals(false, LegacyScreenshotStorage.isSafeLegacyDirectory(base, root))
            java.nio.file.Files.delete(base.toPath())
            check(base.mkdir())
            java.nio.file.Files.createSymbolicLink(root.toPath(), other.toPath())
            assertEquals(false, LegacyScreenshotStorage.isSafeLegacyDirectory(base, root))
            java.nio.file.Files.delete(root.toPath())
            assertEquals(true, LegacyScreenshotStorage.isSafeLegacyDirectory(base, root))
        } finally { dir.deleteRecursively() }
    }
    @Test fun legacyPathRejectsSymbolicLinksIncludingAtomicFiles() {
        val dir = kotlin.io.path.createTempDirectory("screenshot-path").toFile()
        try {
            val target = File(dir, "image.png")
            val unrelated = File(dir, "unrelated").apply { writeText("keep") }
            org.junit.Assert.assertTrue(LegacyScreenshotStorage.isSafeLegacyPath(dir, target))
            for (suffix in listOf("", ".bak", ".new")) {
                val link = File(target.path + suffix).toPath()
                java.nio.file.Files.createSymbolicLink(link, unrelated.toPath())
                try { org.junit.Assert.assertFalse(LegacyScreenshotStorage.isSafeLegacyPath(dir, target)) }
                finally { java.nio.file.Files.delete(link) }
            }
            assertEquals("keep", unrelated.readText())
        } finally { dir.deleteRecursively() }
    }
    @Test fun backupCapacityRejectsOverflowAndFullQuota() {
        val max = LegacyScreenshotStorage.MAX_BACKUP_BYTES
        org.junit.Assert.assertTrue(LegacyScreenshotStorage.hasBackupCapacity(listOf(max, max, max)))
        org.junit.Assert.assertFalse(LegacyScreenshotStorage.hasBackupCapacity(listOf(max, max, max + 1)))
        org.junit.Assert.assertFalse(LegacyScreenshotStorage.hasBackupCapacity(listOf(0, 0, 0, 0)))
        org.junit.Assert.assertFalse(LegacyScreenshotStorage.hasBackupCapacity(listOf(Long.MAX_VALUE, Long.MAX_VALUE)))
        org.junit.Assert.assertFalse(LegacyScreenshotStorage.hasBackupCapacity(listOf(-1)))
    }
    @Test fun backupAcceptsExactLimit() {
        val input = object : java.io.InputStream() {
            var remaining = LegacyScreenshotStorage.MAX_BACKUP_BYTES
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (remaining <= 0) return -1
                val count = minOf(remaining, length.toLong()).toInt()
                remaining -= count
                return count
            }
        }
        var written = 0L
        val output = object : OutputStream() {
            override fun write(value: Int) { written++ }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { written += length }
        }
        LegacyScreenshotStorage.copyBounded(input, output)
        assertEquals(LegacyScreenshotStorage.MAX_BACKUP_BYTES, written)
    }

    @Test fun backupRejectsOversizedInput() {
        val input = object : java.io.InputStream() {
            var remaining = LegacyScreenshotStorage.MAX_BACKUP_BYTES + 1
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (remaining <= 0) return -1
                val count = minOf(remaining, length.toLong()).toInt()
                remaining -= count
                return count
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            LegacyScreenshotStorage.copyBounded(input, java.io.OutputStream.nullOutputStream())
        }
    }
    @Test fun partialWriteRestoresBackupAndReportsFailure() {
        val dir = kotlin.io.path.createTempDirectory("screenshot-replace").toFile()
        try {
            val fresh = File(dir, "new").apply { writeText("new-image") }
            val backup = File(dir, "backup").apply { writeText("old-image") }
            val target = File(dir, "target").apply { writeText("old-image") }
            var attempts = 0
            assertThrows(IOException::class.java) {
                LegacyScreenshotStorage.replaceWithRestore(fresh, backup) {
                    attempts++
                    val output = target.outputStream()
                    if (attempts != 1) output else object : OutputStream() {
                        override fun write(value: Int) { output.write(value); throw IOException("write failed") }
                        override fun close() = output.close()
                    }
                }
            }
            assertEquals(2, attempts)
            assertEquals("old-image", target.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun restoreFailureIsAttachedToWriteFailure() {
        val dir = kotlin.io.path.createTempDirectory("screenshot-replace").toFile()
        try {
            val file = File(dir, "image").apply { writeText("image") }
            val error = assertThrows(LegacyScreenshotStorage.RestoreFailedException::class.java) {
                LegacyScreenshotStorage.replaceWithRestore(file, file) { throw IOException("unavailable") }
            }
            assertEquals(1, error.suppressed.size)
        } finally { dir.deleteRecursively() }
    }
}
