package com.alipay.pi.testing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/** Only report-owned direct files can be presented; no caller path reaches the filesystem. */
internal class HistoryScreenshotPreview(private val filesDir: File) {
    fun read(reportId: String, storedPath: String): JsonObject? {
        return try {
            val bytes = load(reportId, storedPath) ?: return null
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            val sample = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(options.outWidth, options.outHeight) / 360) }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample) ?: return null
            try {
                for (maxSide in listOf(360, 180, 90, 45)) {
                    val scale = minOf(1.0, maxSide.toDouble() / maxOf(bitmap.width, bitmap.height))
                    val small = Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * scale).toInt()), maxOf(1, (bitmap.height * scale).toInt()), true)
                    try {
                        val out = ByteArrayOutputStream()
                        if (!small.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
                        if (out.size() <= 32 * 1024) return JsonObject().apply {
                            addProperty("fileName", File(storedPath).name); addProperty("width", small.width); addProperty("height", small.height)
                            addProperty("image", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)); addProperty("pathAvailable", false)
                        }
                    } finally { if (small !== bitmap) small.recycle() }
                }
                null
            } finally { bitmap.recycle() }
        } catch (_: Exception) { null }
    }
    fun load(reportId: String, storedPath: String): ByteArray? {
        return try {
            if (!Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}").matches(reportId)) return null
            val root = File(filesDir.absoluteFile, EvidenceStorage.SCREENSHOT_DIR)
            val dir = File(root, reportId)
            val source = File(storedPath).absoluteFile
            if (source.parentFile != dir.absoluteFile || !Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.png").matches(source.name) ||
                Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(source.toPath()) ||
                root.canonicalFile != File(filesDir.canonicalFile, EvidenceStorage.SCREENSHOT_DIR) ||
                dir.canonicalFile != File(root.canonicalFile, reportId) || source.canonicalFile != File(dir.canonicalFile, source.name)) return null
            val fd = Os.open(source.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            val bytes = try {
                val stat = Os.fstat(fd)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size !in 1..(8L * 1024 * 1024)) return null
                val data = ByteArray(stat.st_size.toInt()); var offset = 0
                while (offset < data.size) { val n = Os.read(fd, data, offset, data.size - offset); if (n <= 0) return null; offset += n }
                data
            } finally { Os.close(fd) }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outMimeType != "image/png" || options.outWidth <= 0 || options.outHeight <= 0 ||
                options.outWidth.toLong() * options.outHeight > 16_000_000L) return null
            bytes
        } catch (_: Exception) { null }
    }

}
