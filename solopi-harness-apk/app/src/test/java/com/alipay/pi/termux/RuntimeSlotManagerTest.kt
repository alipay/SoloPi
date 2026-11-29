package com.alipay.pi.termux

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RuntimeSlotManagerTest {
    private lateinit var root: File
    private lateinit var active: File
    private lateinit var staging: File
    private lateinit var previous: File
    private lateinit var manager: RuntimeSlotManager

    @Before
    fun setUp() {
        root = Files.createTempDirectory("runtime-slots").toFile()
        active = File(root, "usr")
        staging = File(root, "usr-staging")
        previous = File(root, "usr-previous")
        manager = RuntimeSlotManager(active, staging, previous)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `successful activation keeps old runtime in previous slot`() {
        writeVersion(active, "current")
        writeVersion(staging, "next")

        manager.activate { activated ->
            assertEquals("next", File(activated, "version").readText())
        }

        assertEquals("next", File(active, "version").readText())
        assertEquals("current", File(previous, "version").readText())
        assertFalse(staging.exists())
    }

    @Test
    fun `failed activation restores previous runtime`() {
        writeVersion(active, "current")
        writeVersion(staging, "broken")

        assertThrows(IllegalStateException::class.java) {
            manager.activate { throw IllegalStateException("health check failed") }
        }

        assertEquals("current", File(active, "version").readText())
        assertFalse(previous.exists())
        assertFalse(staging.exists())
    }

    @Test
    fun `interrupted activation recovers healthy previous slot`() {
        writeVersion(active, "broken")
        writeVersion(previous, "healthy")

        val recovered = manager.recoverPreviousIfActiveInvalid { slot ->
            File(slot, "version").takeIf { it.isFile }?.readText() == "healthy"
        }

        assertTrue(recovered)
        assertEquals("healthy", File(active, "version").readText())
        assertFalse(previous.exists())
    }

    @Test
    fun `healthy active slot does not consume previous`() {
        writeVersion(active, "healthy")
        writeVersion(previous, "previous")

        val recovered = manager.recoverPreviousIfActiveInvalid { slot ->
            File(slot, "version").takeIf { it.isFile }?.readText() == "healthy"
        }

        assertFalse(recovered)
        assertTrue(previous.exists())
    }

    @Test
    fun `pruning previous slot does not follow symbolic links`() {
        val protectedDirectory = File(root, "protected").apply { mkdirs() }
        val protectedFile = File(protectedDirectory, "keep").apply { writeText("data") }
        previous.mkdirs()
        Files.createSymbolicLink(File(previous, "external-link").toPath(), protectedDirectory.toPath())

        manager.prunePrevious()

        assertFalse(previous.exists())
        assertTrue(protectedFile.isFile)
        assertEquals("data", protectedFile.readText())
    }

    private fun writeVersion(directory: File, version: String) {
        directory.mkdirs()
        File(directory, "version").writeText(version)
    }
}
