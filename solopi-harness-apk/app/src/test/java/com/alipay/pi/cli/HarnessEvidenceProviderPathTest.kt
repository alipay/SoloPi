package com.alipay.pi.cli

import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HarnessEvidenceProviderPathTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun resolvesFileInsideExportDirectory() {
        val cacheDir = temporaryFolder.newFolder("cache")
        val exportDir = File(cacheDir, HARNESS_EXPORT_DIRECTORY).apply { mkdirs() }
        val archive = File(exportDir, "run.zip").apply { writeText("evidence") }

        val resolved = resolveHarnessEvidenceFile(
            cacheDir,
            listOf(HARNESS_EXPORT_DIRECTORY, "run.zip")
        )

        assertEquals(archive.canonicalFile, resolved)
    }

    @Test(expected = FileNotFoundException::class)
    fun rejectsPathTraversalOutsideExportDirectory() {
        val cacheDir = temporaryFolder.newFolder("cache")
        File(cacheDir, HARNESS_EXPORT_DIRECTORY).mkdirs()
        File(cacheDir, "secret.txt").writeText("secret")

        resolveHarnessEvidenceFile(
            cacheDir,
            listOf(HARNESS_EXPORT_DIRECTORY, "..", "secret.txt")
        )
    }

    @Test(expected = FileNotFoundException::class)
    fun rejectsDirectoryInsteadOfEvidenceFile() {
        val cacheDir = temporaryFolder.newFolder("cache")
        File(cacheDir, "$HARNESS_EXPORT_DIRECTORY/nested").mkdirs()

        resolveHarnessEvidenceFile(cacheDir, listOf(HARNESS_EXPORT_DIRECTORY, "nested"))
    }
}
