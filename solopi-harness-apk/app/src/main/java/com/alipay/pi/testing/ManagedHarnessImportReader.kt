package com.alipay.pi.testing

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Opens only a stable regular file within the managed import directory. */
internal object ManagedHarnessImportReader {
    const val MAX_BYTES = 2 * 1024 * 1024
    data class Result(val content: String? = null, val error: String? = null)

    fun read(root: File?, path: String?): Result {
        if (root == null) return Result(error = "storage_unavailable")
        if (path.isNullOrBlank() || path.length > 4096 || !File(path).isAbsolute) return Result(error = "invalid_import_path")
        return try {
            val rootCanonical = root.canonicalFile
            val raw = File(path)
            val file = raw.canonicalFile
            if (file.parentFile != rootCanonical || file == rootCanonical) return Result(error = "invalid_import_path")
            if (!OsConstants.S_ISREG(Os.lstat(raw.path).st_mode)) return Result(error = "invalid_import_path")
            val descriptor = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            FileInputStream(descriptor).use { input ->
                val before = Os.fstat(descriptor)
                val resolved = Os.stat(file.path)
                if (!OsConstants.S_ISREG(before.st_mode) || !sameFile(before, resolved) ||
                    raw.canonicalFile != file || root.canonicalFile != rootCanonical) {
                    return Result(error = "invalid_import_path")
                }
                if (before.st_size <= 0) return Result(error = "empty_case_file")
                if (before.st_size > MAX_BYTES) return Result(error = "case_file_too_large")
                val output = ByteArrayOutputStream(before.st_size.toInt())
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_BYTES) return Result(error = "case_file_too_large")
                    output.write(buffer, 0, count)
                }
                val bytes = output.toByteArray()
                // A second read also detects same-second modifications on Android 8 and 9,
                // where StructStat does not expose nanosecond timestamps.
                Os.lseek(descriptor, 0, OsConstants.SEEK_SET)
                var offset = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > bytes.size - offset) return Result(error = "case_file_changed")
                    for (index in 0 until count) {
                        if (buffer[index] != bytes[offset + index]) return Result(error = "case_file_changed")
                    }
                    offset += count
                }
                val after = Os.fstat(descriptor)
                if (!sameFile(before, after) || !sameMetadata(before, after) ||
                    bytes.size.toLong() != before.st_size || offset != bytes.size || raw.canonicalFile != file || root.canonicalFile != rootCanonical ||
                    !sameFile(after, Os.stat(file.path))) return Result(error = "case_file_changed")
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                Result(content = decoder.decode(ByteBuffer.wrap(bytes)).toString())
            }
        } catch (_: Exception) {
            Result(error = "case_file_unavailable")
        }
    }

    private fun sameFile(a: StructStat, b: StructStat): Boolean = a.st_dev == b.st_dev && a.st_ino == b.st_ino

    private fun sameMetadata(a: StructStat, b: StructStat): Boolean {
        if (a.st_size != b.st_size || a.st_mtime != b.st_mtime || a.st_ctime != b.st_ctime) return false
        return if (Build.VERSION.SDK_INT >= 28) {
            a.st_mtim.tv_nsec == b.st_mtim.tv_nsec && a.st_ctim.tv_nsec == b.st_ctim.tv_nsec
        } else true
    }
}
