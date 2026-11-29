package com.alipay.pi.testing

import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.termux.RuntimeStoragePolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

class EvidenceQuotaExceededException(message: String) : IOException(message)

/** Shared quota accounting and safe file operations for persisted test evidence. */
class EvidenceStorage(private val filesDir: File) {
    private val screenshotRoot = File(filesDir, SCREENSHOT_DIR)
    private val logcatRoot = File(filesDir, LOGCAT_DIR)
    private val lock = Any()

    @Volatile
    private var accountedBytes: Long? = null

    fun requireNewRunAllowed() = synchronized(lock) {
        val usedBytes = refreshUsageLocked()
        RuntimeStoragePolicy.requireBelowBlockThreshold(
            usedBytes,
            RuntimeStoragePolicy.EVIDENCE_HARD_QUOTA_BYTES,
            "test evidence"
        )
    }

    fun usedBytes(): Long = synchronized(lock) { refreshUsageLocked() }

    fun refreshUsage() {
        synchronized(lock) { refreshUsageLocked() }
    }

    fun writeBytes(file: File, bytes: ByteArray) {
        val managedFile = requireManaged(file)
        synchronized(lock) {
            val usedBytes = accountedBytes ?: refreshUsageLocked()
            val existingBytes = managedFile.takeIf(File::isFile)?.length()?.coerceAtLeast(0L) ?: 0L
            val quotaError = RuntimeStoragePolicy.projectedHardQuotaError(
                usedBytes = usedBytes,
                replacedBytes = existingBytes,
                newBytes = bytes.size.toLong(),
                hardQuotaBytes = RuntimeStoragePolicy.EVIDENCE_HARD_QUOTA_BYTES,
                scope = "test evidence"
            )
            if (quotaError != null) throw EvidenceQuotaExceededException(quotaError)
            managedFile.parentFile?.mkdirs()
            try {
                FileOutputStream(managedFile, false).use { it.write(bytes) }
                accountedBytes = RuntimeStoragePolicy.projectedUsage(
                    usedBytes,
                    existingBytes,
                    bytes.size.toLong()
                )
            } catch (error: IOException) {
                refreshUsageLocked()
                throw error
            }
        }
    }

    fun writeText(file: File, text: String) {
        writeBytes(file, text.toByteArray(Charsets.UTF_8))
    }

    fun runLogcatFile(runId: String): File =
        requireManaged(File(logcatRoot, "run_$runId.logcat"))

    /**
     * Opens a replacement output whose every write reserves quota before bytes reach disk.
     * Accounting remains conservative after an I/O failure and is refreshed at the next run.
     */
    fun openOutput(file: File): OutputStream {
        val managedFile = requireManaged(file)
        val delegate = synchronized(lock) {
            val usedBytes = accountedBytes ?: refreshUsageLocked()
            val existingBytes = managedFile.takeIf(File::isFile)?.length()?.coerceAtLeast(0L) ?: 0L
            accountedBytes = RuntimeStoragePolicy.projectedUsage(usedBytes, existingBytes, 0L)
            managedFile.parentFile?.mkdirs()
            try {
                FileOutputStream(managedFile, false)
            } catch (error: IOException) {
                refreshUsageLocked()
                throw error
            }
        }
        return object : OutputStream() {
            override fun write(value: Int) {
                reserve(1L)
                delegate.write(value)
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length <= 0) return
                reserve(length.toLong())
                delegate.write(bytes, offset, length)
            }

            override fun flush() = delegate.flush()

            override fun close() = delegate.close()

            private fun reserve(additionalBytes: Long) {
                synchronized(lock) {
                    val usedBytes = accountedBytes ?: refreshUsageLocked()
                    val quotaError = RuntimeStoragePolicy.projectedHardQuotaError(
                        usedBytes = usedBytes,
                        replacedBytes = 0L,
                        newBytes = additionalBytes,
                        hardQuotaBytes = RuntimeStoragePolicy.EVIDENCE_HARD_QUOTA_BYTES,
                        scope = "test evidence"
                    )
                    if (quotaError != null) throw EvidenceQuotaExceededException(quotaError)
                    accountedBytes = RuntimeStoragePolicy.projectedUsage(
                        usedBytes,
                        replacedBytes = 0L,
                        newBytes = additionalBytes
                    )
                }
            }
        }
    }

    fun deleteReport(report: TestReportEntity) {
        synchronized(lock) {
            require(safeIdentifier(report.id)) { "Invalid report evidence identifier" }
            deleteManaged(File(screenshotRoot, report.id))
            deleteManaged(File(logcatRoot, "${report.id}.logcat"))
            deleteManaged(File(logcatRoot, "${report.id}_all.logcat"))
            // Code security: persisted paths may name another report; only delete this report's
            // deterministic evidence paths. A shared run log belongs to the whole run.
            refreshUsageLocked()
        }
    }

    fun deleteRun(runId: String, reports: List<TestReportEntity>) {
        synchronized(lock) {
            require(safeIdentifier(runId) && reports.all { safeIdentifier(it.id) }) { "Invalid run evidence identifier" }
            reports.forEach { report ->
                deleteManaged(File(screenshotRoot, report.id))
                deleteManaged(File(logcatRoot, "${report.id}.logcat"))
                deleteManaged(File(logcatRoot, "${report.id}_all.logcat"))
            }
            deleteManaged(File(logcatRoot, "run_$runId.logcat"))
            refreshUsageLocked()
        }
    }

    private fun refreshUsageLocked(): Long {
        val screenshots = RuntimeStoragePolicy.directorySize(screenshotRoot)
        val logcat = RuntimeStoragePolicy.directorySize(logcatRoot)
        val total = if (Long.MAX_VALUE - screenshots < logcat) Long.MAX_VALUE else screenshots + logcat
        accountedBytes = total
        return total
    }

    private fun safeIdentifier(id: String): Boolean = id.isNotEmpty() && id.length <= 255 &&
        id != "." && id != ".." && '/' !in id && '\\' !in id

    private fun requireManaged(file: File): File {
        val target = file.toPath().toAbsolutePath().normalize()
        val root = listOf(screenshotRoot, logcatRoot)
            .map { it.toPath().toAbsolutePath().normalize() }
            .firstOrNull(target::startsWith)
            ?: throw SecurityException("Evidence path is outside managed roots: $file")

        var current = root
        val relative = root.relativize(target)
        relative.forEach { segment ->
            current = current.resolve(segment)
            if (Files.isSymbolicLink(current)) {
                throw SecurityException("Evidence path contains a symbolic link: $file")
            }
        }
        return target.toFile()
    }

    private fun deleteManaged(file: File) {
        val managed = requireManaged(file)
        deleteWithoutFollowingLinks(managed)
    }

    private fun deleteWithoutFollowingLinks(file: File) {
        val path = file.toPath()
        if (!file.exists() && !Files.isSymbolicLink(path)) return
        if (!Files.isSymbolicLink(path) && file.isDirectory) {
            file.listFiles().orEmpty().forEach(::deleteWithoutFollowingLinks)
        }
        Files.deleteIfExists(path)
    }

    companion object {
        const val SCREENSHOT_DIR = "test_screenshots"
        const val LOGCAT_DIR = "test_logcat"
    }
}
