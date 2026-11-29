package com.alipay.pi.cli

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** Streams exported Harness artifacts to DUMP-permission callers without requiring run-as. */
class HarnessEvidenceProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Evidence provider is read-only")
        val appContext = context ?: throw FileNotFoundException("Provider is not attached")
        if (uri.authority != "${appContext.packageName}.evidence") {
            throw FileNotFoundException("Unexpected evidence authority")
        }
        val requested = resolveHarnessEvidenceFile(appContext.cacheDir, uri.pathSegments)
        return ParcelFileDescriptor.open(requested, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = when (uri.lastPathSegment?.substringAfterLast('.', "")) {
        "zip" -> "application/zip"
        "json" -> "application/json"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        else -> "application/octet-stream"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri =
        throw UnsupportedOperationException("Evidence provider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Evidence provider is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("Evidence provider is read-only")
}

internal const val HARNESS_EXPORT_DIRECTORY = "harness_exports"

internal fun resolveHarnessEvidenceFile(cacheDir: File, pathSegments: List<String>): File {
    if (pathSegments.size < 2 || pathSegments.first() != HARNESS_EXPORT_DIRECTORY) {
        throw FileNotFoundException("Invalid evidence path")
    }

    val root = File(cacheDir, HARNESS_EXPORT_DIRECTORY).canonicalFile
    val requested = File(cacheDir, pathSegments.joinToString(File.separator)).canonicalFile
    val insideRoot = requested.path.startsWith(root.path + File.separator)
    if (!insideRoot || !requested.isFile) throw FileNotFoundException("Evidence file not found")
    return requested
}
