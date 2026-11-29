package com.alipay.pi.testing

import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.termux.RuntimeStoragePolicy
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeNoException
import org.junit.rules.TemporaryFolder

class EvidenceStorageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `new run is rejected when evidence reaches ninety percent`() {
        val root = temporaryFolder.newFolder("quota")
        sparseFile(
            File(root, "test_logcat/existing.logcat"),
            RuntimeStoragePolicy.EVIDENCE_HARD_QUOTA_BYTES / 100L *
                RuntimeStoragePolicy.QUOTA_BLOCK_PERCENT
        )

        assertThrows(IllegalStateException::class.java) {
            EvidenceStorage(root).requireNewRunAllowed()
        }
    }

    @Test
    fun `bounded output rejects bytes that reach hard quota`() {
        val root = temporaryFolder.newFolder("bounded")
        sparseFile(
            File(root, "test_logcat/existing.logcat"),
            RuntimeStoragePolicy.EVIDENCE_HARD_QUOTA_BYTES - 4L
        )
        val storage = EvidenceStorage(root)

        assertThrows(EvidenceQuotaExceededException::class.java) {
            storage.writeBytes(File(root, "test_screenshots/new/image.png"), ByteArray(4))
        }
    }

    @Test
    fun `report deletion removes managed evidence but preserves external path`() {
        val root = temporaryFolder.newFolder("delete")
        val external = temporaryFolder.newFile("external.logcat").apply { writeText("keep") }
        val reportId = "report-1"
        File(root, "test_screenshots/$reportId/evidence.json").apply {
            parentFile?.mkdirs()
            writeText("{}")
        }
        File(root, "test_logcat/$reportId.logcat").apply {
            parentFile?.mkdirs()
            writeText("log")
        }
        val report = TestReportEntity(
            id = reportId,
            caseId = "case-1",
            caseName = "case",
            status = TestStatus.PASSED,
            logcatPath = external.absolutePath,
            evidenceManifestPath = File(root, "test_screenshots/$reportId/evidence.json").absolutePath
        )

        EvidenceStorage(root).deleteReport(report)

        assertFalse(File(root, "test_screenshots/$reportId").exists())
        assertFalse(File(root, "test_logcat/$reportId.logcat").exists())
        assertTrue(external.exists())
    }

    @Test
    fun `report deletion refuses a symbolic link without deleting its target`() {
        val root = temporaryFolder.newFolder("symlink")
        val external = temporaryFolder.newFolder("external-evidence")
        val externalFile = File(external, "keep.txt").apply { writeText("keep") }
        val reportId = "report-link"
        val link = File(root, "test_screenshots/$reportId")
        link.parentFile?.mkdirs()
        try {
            Files.createSymbolicLink(link.toPath(), external.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }
        val report = TestReportEntity(
            id = reportId,
            caseId = "case-1",
            caseName = "case",
            status = TestStatus.PASSED
        )

        assertThrows(SecurityException::class.java) {
            EvidenceStorage(root).deleteReport(report)
        }
        assertTrue(externalFile.exists())
    }

    private fun sparseFile(file: File, length: Long) {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { it.setLength(length) }
    }
}
