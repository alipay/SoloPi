package com.alipay.pi.testing

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Read-only access to a tree explicitly granted through the system document picker. */
internal class LegacyHistoryDocuments(private val resolver: ContentResolver, private val tree: Uri) {
    data class Document(val id: String, val name: String, val directory: Boolean, val size: Long?, val modifiedAt: Long?)

    fun rootId(): String = DocumentsContract.getTreeDocumentId(tree)

    fun children(parentId: String): List<Document> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val result = ArrayList<Document>()
        val names = HashSet<String>()
        val ids = HashSet<String>()
        val cursor = resolver.query(children, projection, null, null, null)
            ?: throw IOException("Document provider returned no directory cursor")
        cursor.use {
            while (it.moveToNext()) {
                if (result.size >= MAX_CHILDREN) throw IOException("Document directory exceeds the entry limit")
                val id = it.getString(0) ?: throw IOException("Document has no identifier")
                val name = it.getString(1) ?: throw IOException("Document has no name")
                if (!LegacyHistoryFormat.isSafeSegment(name) || !names.add(name) || !ids.add(id)) {
                    throw IOException("Document directory has invalid or duplicate entries")
                }
                result.add(Document(id, name, it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                    if (it.isNull(3)) null else it.getLong(3), if (it.isNull(4)) null else it.getLong(4)))
            }
        }
        return result
    }

    fun readPrefix(document: Document, limit: Int): Pair<ByteArray, Boolean> {
        require(!document.directory && limit in 1..MAX_READ_BYTES)
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, document.id)
        val stream = resolver.openInputStream(uri) ?: throw IOException("Document cannot be opened")
        val output = ByteArrayOutputStream()
        stream.use { input ->
            val buffer = ByteArray(8192)
            while (output.size() <= limit) {
                val count = input.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
                if (count < 0) break
                if (count == 0) throw IOException("Document read made no progress")
                output.write(buffer, 0, count)
            }
        }
        val bytes = output.toByteArray()
        return bytes.copyOf(minOf(bytes.size, limit)) to (bytes.size > limit)
    }

    fun <T> readChart(document: Document, parse: (java.io.InputStream) -> T): T {
        require(!document.directory)
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, document.id)
        val stream = resolver.openInputStream(uri) ?: throw IOException("Document cannot be opened")
        return BoundedLegacyChartStream(stream, 32L * 1024 * 1024).use(parse)
    }

    private companion object {
        const val MAX_CHILDREN = 2048
        const val MAX_READ_BYTES = 8 * 1024 * 1024
    }
}

internal class BoundedLegacyChartStream(input: java.io.InputStream, private val limit: Long) : java.io.FilterInputStream(input) {
    private var count = 0L
    override fun read(): Int {
        val value = super.read()
        if (value >= 0 && ++count > limit) throw IOException("Performance file exceeds chart limit")
        return value
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val allowed = minOf(length.toLong(), limit - count + 1).toInt()
        val result = `in`.read(buffer, offset, allowed)
        if (result > 0) { count += result; if (count > limit) throw IOException("Performance file exceeds chart limit") }
        if (result == 0) throw IOException("Document read made no progress")
        return result
    }
}
