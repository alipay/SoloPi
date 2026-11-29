package com.alipay.pi.testing

import android.Manifest
import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import java.io.File

internal object LegacyScreenshotStorage {
    private const val RELATIVE_PATH = "Pictures/solopi/screenshots/"
    internal const val MAX_BACKUP_BYTES = 32L * 1024 * 1024
    private const val MAX_RETAINED_BACKUPS = 4
    internal data class ExportedBackup(val name: String, val size: Long, val sha256: String)
    internal data class ExportedBackups(val files: List<ExportedBackup>)
    internal data class DiscardResult(val deleted: Int, val complete: Boolean)

    @Synchronized
    fun hasBackups(context: Context): Boolean = backupFiles(context).isNotEmpty()

    @Synchronized
    fun exportBackups(context: Context, output: java.io.OutputStream): ExportedBackups {
        val files = backupFiles(context)
        check(files.isNotEmpty() && files.size <= MAX_RETAINED_BACKUPS) { "Invalid backup count" }
        val exported = mutableListOf<ExportedBackup>()
        java.util.zip.ZipOutputStream(output).use { zip ->
            files.forEachIndexed { index, file ->
                check(!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isFile && file.length() in 0..MAX_BACKUP_BYTES) {
                    "Invalid backup file"
                }
                val size = file.length()
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                zip.putNextEntry(java.util.zip.ZipEntry("backup-${index + 1}${if (file.name.endsWith(".partial")) ".partial" else ".png"}"))
                file.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    var copied = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(count > 0 && copied + count <= size) { "Backup changed during export" }
                        digest.update(buffer, 0, count)
                        zip.write(buffer, 0, count)
                        copied += count
                    }
                    check(copied == size) { "Backup changed during export" }
                }
                zip.closeEntry()
                exported.add(ExportedBackup(file.name, size, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }))
            }
        }
        return ExportedBackups(exported)
    }

    /** Delete only the exact set successfully exported in this process after explicit confirmation. */
    @Synchronized
    fun discardExportedBackups(context: Context, exported: ExportedBackups): DiscardResult {
        val files = backupFiles(context)
        if (exported.files.isEmpty() || exported.files.size > MAX_RETAINED_BACKUPS || files.size != exported.files.size ||
            files.map { it.name } != exported.files.map { it.name }) return DiscardResult(0, false)
        for ((file, expected) in files.zip(exported.files)) {
            if (java.nio.file.Files.isSymbolicLink(file.toPath()) || !file.isFile || file.length() != expected.size ||
                expected.size !in 0..MAX_BACKUP_BYTES) return DiscardResult(0, false)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var read = 0L
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0 || read + count > expected.size) return DiscardResult(0, false)
                    digest.update(buffer, 0, count); read += count
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (read != expected.size || hash != expected.sha256) return DiscardResult(0, false)
        }
        var deleted = 0
        for (file in files) {
            if (!runCatching { file.delete() }.getOrDefault(false)) return DiscardResult(deleted, false)
            deleted++
        }
        return DiscardResult(deleted, true)
    }

    private fun backupFiles(context: Context): List<File> {
        val dir = File(context.noBackupFilesDir, "legacy-screenshot-backups")
        if (!dir.exists()) return emptyList()
        check(!java.nio.file.Files.isSymbolicLink(dir.toPath()) && dir.isDirectory) { "Invalid backup directory" }
        return requireNotNull(dir.listFiles()).filter {
            it.name.startsWith("legacy-shot-backup-") && (it.name.endsWith(".png") || it.name.endsWith(".partial"))
        }.sortedBy { it.name }
    }

    @Synchronized
    fun save(context: Context, name: String, bitmap: Bitmap): String {
        val fileName = LegacyScreenshotName.fileName(name)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveMedia(context, fileName, bitmap)
        } else {
            require(context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
                "Screenshot storage permission required"
            }
            @Suppress("DEPRECATION")
            val base = File(Environment.getExternalStorageDirectory(), "solopi")
            val root = File(base, "screenshots")
            check(isSafeLegacyDirectory(base, root)) {
                "Invalid screenshot directory"
            }
            check(root.isDirectory || root.mkdirs()) { "Screenshot directory unavailable" }
            val file = File(root, fileName)
            check(isSafeLegacyPath(root, file)) {
                "Invalid screenshot path"
            }
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Screenshot encoding failed" }
                atomic.finishWrite(output)
            } catch (e: Exception) {
                atomic.failWrite(output)
                throw e
            }
            file.absolutePath
        }
    }

    internal fun isSafeLegacyDirectory(base: File, root: File): Boolean =
        !java.nio.file.Files.isSymbolicLink(base.toPath()) && !java.nio.file.Files.isSymbolicLink(root.toPath())

    internal fun isSafeLegacyPath(root: File, file: File): Boolean =
        file.canonicalFile.parentFile == root.canonicalFile &&
            listOf(file, File(file.path + ".bak"), File(file.path + ".new"))
                .none { java.nio.file.Files.isSymbolicLink(it.toPath()) }

    private fun saveMedia(context: Context, name: String, bitmap: Bitmap): String {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val existing = mutableListOf<Pair<Long, String?>>()
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.OWNER_PACKAGE_NAME)
        requireNotNull(resolver.query(collection, projection,
            "${MediaStore.Images.Media.RELATIVE_PATH}=? AND ${MediaStore.Images.Media.DISPLAY_NAME}=?",
            arrayOf(RELATIVE_PATH, name), null)).use { cursor ->
            while (cursor.moveToNext()) existing.add(cursor.getLong(0) to cursor.getString(1))
        }
        check(existing.size <= 1 && existing.all { it.second == context.packageName }) { "Screenshot name is already in use" }
        existing.singleOrNull()?.let { (id, _) ->
            val backupDir = File(context.noBackupFilesDir, "legacy-screenshot-backups")
            check(backupDir.isDirectory || backupDir.mkdirs()) { "Screenshot backup storage unavailable" }
            val retained = requireNotNull(backupDir.listFiles()) { "Screenshot backup storage unavailable" }
                .filter { it.name.startsWith("legacy-shot-backup-") && (it.name.endsWith(".png") || it.name.endsWith(".partial")) }
            if (retained.any { it.name.startsWith("legacy-shot-backup-$id-") }) throw UnresolvedBackupException()
            check(hasBackupCapacity(retained.map { it.length() })) {
                "Screenshot backup capacity exhausted"
            }
            val uri = ContentUris.withAppendedId(collection, id)
            val newFile = File.createTempFile("legacy-shot-new-", ".png", context.cacheDir)
            var backup: File? = null
            var partial: File? = null
            var retainBackup = false
            try {
                newFile.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "Screenshot encoding failed" } }
                partial = File.createTempFile("legacy-shot-backup-$id-", ".partial", backupDir)
                requireNotNull(resolver.openInputStream(uri)).use { input ->
                    java.io.FileOutputStream(partial).use { output -> copyBounded(input, output); output.fd.sync() }
                }
                val destination = File(backupDir, partial.name.removeSuffix(".partial") + ".png")
                publishBackup(partial, destination)
                backup = destination
                try {
                    replaceWithRestore(newFile, backup) { requireNotNull(resolver.openOutputStream(uri, "wt")) }
                } catch (error: RestoreFailedException) {
                    retainBackup = true
                    throw error
                }
                return uri.toString()
            } finally {
                newFile.delete()
                partial?.delete()
                if (!retainBackup) backup?.delete()
            }
        }
        val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        })) { "Screenshot media insert failed" }
        try {
            requireNotNull(resolver.query(uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.OWNER_PACKAGE_NAME), null, null, null)).use {
                check(it.moveToFirst() && it.getString(0) == name && it.getString(1) == RELATIVE_PATH &&
                    it.getString(2) == context.packageName) { "Screenshot media identity mismatch" }
            }
            requireNotNull(resolver.openOutputStream(uri, "wt")).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "Screenshot encoding failed" }
            }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null) == 1) { "Screenshot publication failed" }
            return uri.toString()
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    internal class UnresolvedBackupException : IllegalStateException("Previous screenshot replacement needs recovery")

    internal class RestoreFailedException(cause: Exception, restoreError: Exception) :
        java.io.IOException("Screenshot replacement and restore failed", cause) {
        init { addSuppressed(restoreError) }
    }

    internal fun publishBackup(partial: File, destination: File) {
        java.nio.file.Files.move(partial.toPath(), destination.toPath())
    }

    internal fun hasBackupCapacity(lengths: List<Long>): Boolean {
        if (lengths.size >= MAX_RETAINED_BACKUPS) return false
        var remaining = MAX_BACKUP_BYTES * (MAX_RETAINED_BACKUPS - 1)
        for (length in lengths) {
            if (length < 0 || length > remaining) return false
            remaining -= length
        }
        return true
    }

    internal fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(count > 0) { "Screenshot backup read made no progress" }
            total += count
            require(total <= MAX_BACKUP_BYTES) { "Existing screenshot exceeds backup limit" }
            output.write(buffer, 0, count)
        }
    }

    internal fun replaceWithRestore(newFile: File, backup: File, openOutput: () -> java.io.OutputStream) {
        fun write(file: File) = openOutput().use { output -> file.inputStream().use { it.copyTo(output) } }
        try {
            write(newFile)
        } catch (error: Exception) {
            try { write(backup) } catch (restoreError: Exception) { throw RestoreFailedException(error, restoreError) }
            throw error
        }
    }
}
