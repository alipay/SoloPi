package com.alipay.pi.testing

import android.system.Os
import android.system.OsConstants
import com.alipay.pi.cli.HarnessEvidenceSanitizer
import com.alipay.pi.data.db.TestReportEntity
import com.google.gson.JsonObject
import java.io.File
import java.nio.file.Files

/** Read only the deterministic log belonging to this report, never an arbitrary persisted path. */
internal class HistoryLogPreview(private val filesDir: File) {
    fun read(report: TestReportEntity, includeText: Boolean): JsonObject? {
      return try {
        val id = report.id.takeIf { ID.matches(it) } ?: return null
        val supplied = report.logcatPath?.let(::File) ?: return null
        val root = File(filesDir.absoluteFile, EvidenceStorage.LOGCAT_DIR)
        if (Files.isSymbolicLink(root.toPath()) || root.canonicalFile != File(filesDir.canonicalFile, EvidenceStorage.LOGCAT_DIR)) return null
        val allowedNames = setOf("$id.logcat", "${id}_all.logcat")
        if (supplied.name !in allowedNames || supplied.absoluteFile != File(root, supplied.name).absoluteFile ||
            Files.isSymbolicLink(supplied.toPath()) || supplied.canonicalFile != File(root.canonicalFile, supplied.name)) return null
        val fd = Os.open(supplied.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        try {
            val stats = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stats.st_mode)) return null
            val result = JsonObject().apply {
                addProperty("fileName", supplied.name); addProperty("sizeBytes", stats.st_size)
                addProperty("modifiedAt", stats.st_mtime * 1_000L); addProperty("pathAvailable", false)
                addProperty("contentAvailable", includeText); addProperty("contentLimitBytes", LIMIT)
            }
            if (includeText) {
                val bytes = ByteArray(LIMIT + 1)
                var count = 0
                while (count < bytes.size) {
                    val read = Os.read(fd, bytes, count, bytes.size - count)
                    if (read <= 0) break
                    count += read
                }
                val truncated = count > LIMIT || stats.st_size > LIMIT
                result.addProperty("text", HarnessEvidenceSanitizer.redactText(String(bytes, 0, minOf(count, LIMIT), Charsets.UTF_8)))
                result.addProperty("charset", "UTF-8"); result.addProperty("truncated", truncated)
            }
            result
        } finally { runCatching { Os.close(fd) } }
      } catch (_: Exception) { null }
    }

    companion object {
        private val ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private const val LIMIT = 64 * 1024
    }
}
