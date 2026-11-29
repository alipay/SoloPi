package com.alipay.pi.testing

import android.content.Context
import android.net.Uri
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException

internal fun <T> deleteLegacyEntries(entries: List<T>, delete: (T) -> Boolean): LegacyHistoryStore.DeleteResult {
    var count = 0
    for (entry in entries) {
        if (!delete(entry)) return LegacyHistoryStore.DeleteResult(false, count, "delete_failed")
        count++
    }
    return LegacyHistoryStore.DeleteResult(true, count)
}

/** Resolves old history from the selected SoloPi tree and deletes records only with explicit write authorization. */
internal class LegacyHistoryStore(private val context: Context) {
    data class Record(val id: String, val kind: String, val tree: Uri, val folder: LegacyHistoryDocuments.Document,
        val files: List<LegacyHistoryDocuments.Document>, val info: JsonObject?, val infoError: String?)

    fun configured(): Boolean = prefs().getString(KEY_TREE, null) != null

    fun performanceChart(record: Record, fileName: String, checkCancellation: () -> Unit = {}): LegacyPerformanceChart {
        require(record.kind == "performance" && prefs().getString(KEY_TREE, null) == record.tree.toString())
        val file = record.files.singleOrNull { it.name == fileName && LegacyHistoryFormat.performanceFile(it.name) != null }
            ?: throw IOException("Performance file unavailable")
        val docs = LegacyHistoryDocuments(context.contentResolver, record.tree)
        val current = docs.children(record.folder.id).singleOrNull { it.id == file.id && it.name == file.name && !it.directory }
            ?: throw IOException("Performance file changed")
        return docs.readChart(current) { input ->
            parseLegacyPerformanceChart(input.reader(charset(csvCharset(context))), checkCancellation)
        }
    }

    data class DeleteResult(val success: Boolean, val deletedFiles: Int, val error: String? = null)

    /** Caller must hold the relevant activity gate while this bounded operation runs. */
    fun deleteRecord(record: Record): DeleteResult = synchronized(Companion) {
        val resolver = context.contentResolver
        if (prefs().getString(KEY_TREE, null) != record.tree.toString() || !prefs().getBoolean(KEY_WRITE_ENABLED, false) ||
            resolver.persistedUriPermissions.none { it.uri == record.tree && it.isWritePermission }) {
            return DeleteResult(false, 0, "legacy_write_permission_unavailable")
        }
        val docs = LegacyHistoryDocuments(resolver, record.tree)
        val root = docs.children(docs.rootId())
        val containerName = if (record.kind == "replay") "replay" else if (record.kind == "performance") "records" else return DeleteResult(false, 0, "unsafe_record_layout")
        val container = root.singleOrNull { it.directory && it.name == containerName }
            ?: return DeleteResult(false, 0, "record_not_found")
        val folder = docs.children(container.id).singleOrNull { it.directory && it.id == record.folder.id && it.name == record.folder.name }
            ?: return DeleteResult(false, 0, "record_not_found")
        val children = docs.children(folder.id)
        if (children.size > 256 || children.any { it.directory }) return DeleteResult(false, 0, "unsafe_record_layout")
        val ordered = children.sortedWith(compareBy<LegacyHistoryDocuments.Document> {
            if (record.kind == "replay") it.name == "info.json" else it.name.endsWith(".csv")
        }.thenBy { it.name })
        return deleteLegacyEntries(ordered) { child ->
            val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(record.tree, child.id)
            runCatching { android.provider.DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
        }.let { result ->
            if (!result.success) return result
            val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(record.tree, folder.id)
            if (runCatching { android.provider.DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)) result
            else DeleteResult(false, result.deletedFiles, "delete_failed")
        }
    }

    fun records(kind: String): List<Record> {
        val uri = prefs().getString(KEY_TREE, null)?.let(Uri::parse) ?: return emptyList()
        val docs = LegacyHistoryDocuments(context.contentResolver, uri)
        val root = docs.children(docs.rootId())
        val container = root.singleOrNull { it.directory && it.name == if (kind == "replay") "replay" else "records" }
            ?: return emptyList()
        val folders = docs.children(container.id).filter { it.directory && (kind == "replay" || LegacyHistoryFormat.isPerformanceFolder(it.name)) }
        if (folders.size > 256) throw IOException("Legacy history exceeds the record limit")
        var scannedEntries = 0
        var metadataBytes = 0
        return folders
            .mapNotNull { folder ->
                val children = docs.children(folder.id)
                scannedEntries += children.size
                if (scannedEntries > 8192) throw IOException("Legacy history exceeds the total entry limit")
                val files = children.filterNot { it.directory }
                val infoFile = files.singleOrNull { it.name == "info.json" }
                if (kind == "replay" && infoFile == null) return@mapNotNull null
                val csv = if (kind == "performance") files.filter { LegacyHistoryFormat.performanceFile(it.name) != null } else files
                if (kind == "performance" && csv.isEmpty()) return@mapNotNull null
                var infoError: String? = null
                val info = infoFile?.let {
                    val (bytes, truncated) = docs.readPrefix(it, 256 * 1024)
                    metadataBytes += bytes.size
                    if (metadataBytes > 2 * 1024 * 1024) throw IOException("Legacy history metadata exceeds the total size limit")
                    if (truncated) { infoError = "content_limit"; null }
                    else runCatching {
                        val text = bytes.toString(Charsets.UTF_8)
                        require(ImportJsonDepth.isAllowed(text))
                        JsonParser.parseString(text).asJsonObject
                    }
                        .getOrElse { infoError = "invalid_json"; null }
                }
                Record(LegacyHistoryFormat.id(kind, folder.name), kind, uri, folder, csv, info, infoError)
            }
    }

    fun summary(record: Record): JsonObject = JsonObject().apply {
        addProperty("id", record.id); addProperty("kind", record.kind)
        addProperty("modifiedAt", record.folder.modifiedAt ?: 0L); addProperty("pathAvailable", false)
        addProperty("storage", "legacy-document-tree")
        if (record.kind == "replay") {
            addProperty("metadataAvailable", record.info != null)
            record.infoError?.let { addProperty("metadataError", it) }
            record.info?.let { info ->
                listOf("caseName", "targetApp", "targetAppPkg", "targetAppVersion", "startTime", "endTime",
                    "exceptionMessage", "exceptionStep", "exceptionStepId", "platform", "platformVersion")
                    .forEach { key -> info.get(key)?.let { add(key, it.deepCopy()) } }
                addProperty("status", if (info.get("exceptionMessage") == null || info.get("exceptionMessage").isJsonNull) "passed" else "failed")
            }
        } else {
            val parsed = record.files.mapNotNull { LegacyHistoryFormat.performanceFile(it.name) }
            addProperty("startTime", parsed.minOf { it.startTime }); addProperty("endTime", parsed.maxOf { it.endTime })
            addProperty("fileCount", record.files.size)
            add("metrics", JsonArray().apply { parsed.take(20).forEach { add(it.name) } })
            addProperty("metricsTruncated", parsed.size > 20)
        }
    }

    fun detail(record: Record): JsonObject {
        val docs = LegacyHistoryDocuments(context.contentResolver, record.tree)
        val csvCharset = charset(csvCharset(context))
        return summary(record).apply {
            record.info?.let { add("info", it.deepCopy()) }
            if (record.kind == "replay") {
                add("screenshots", screenshotPreviews(record, docs, 0))
                addProperty("screenshotsTruncated", (record.info?.get("screenshots")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0) > 8)
            }
            val files = JsonArray()
            var remaining = 512 * 1024
            record.files.sortedBy { it.name }.take(64).forEach { file ->
                val descriptor = JsonObject().apply {
                    addProperty("fileName", file.name); file.size?.let { addProperty("sizeBytes", it) }
                    file.modifiedAt?.let { addProperty("modifiedAt", it) }; addProperty("pathAvailable", false)
                    LegacyHistoryFormat.performanceFile(file.name)?.let {
                        addProperty("name", it.name); addProperty("source", it.source)
                        addProperty("startTime", it.startTime); addProperty("endTime", it.endTime)
                    }
                }
                if (record.kind == "performance" && remaining > 0) {
                    val limit = minOf(64 * 1024, remaining)
                    val (bytes, truncated) = docs.readPrefix(file, limit)
                    descriptor.add("preview", JsonObject().apply {
                        addProperty("text", bytes.toString(csvCharset)); addProperty("charset", csvCharset.name())
                        addProperty("truncated", truncated); addProperty("contentLimitBytes", limit)
                    })
                    remaining -= bytes.size
                }
                files.add(descriptor)
            }
            add("files", files); addProperty("filesTruncated", record.files.size > 64 || remaining == 0)
            if (record.kind == "replay") {
                val names = listOf("device.json" to "device", "steps.json" to "steps", "actions.json" to "actions", "running.log" to "log")
                names.forEach { (fileName, key) ->
                    val file = record.files.singleOrNull { it.name == fileName } ?: return@forEach
                    val limit = minOf(remaining, when (key) { "device" -> 128 * 1024; "log" -> 64 * 1024; else -> 256 * 1024 })
                    val item = JsonObject().apply { addProperty("fileName", fileName); addProperty("pathAvailable", false) }
                    if (limit == 0) {
                        item.addProperty("contentAvailable", false); item.addProperty("reason", "total_content_limit")
                    } else {
                        val (bytes, truncated) = docs.readPrefix(file, limit)
                        remaining -= bytes.size
                        item.addProperty("contentLimitBytes", limit)
                        if (key == "log") {
                            item.addProperty("text", bytes.toString(Charsets.UTF_8)); item.addProperty("charset", "UTF-8")
                            item.addProperty("truncated", truncated)
                        } else {
                            item.addProperty("format", "json")
                            if (truncated) {
                                item.addProperty("contentAvailable", false); item.addProperty("reason", "content_limit")
                            } else {
                                val text = bytes.toString(Charsets.UTF_8)
                                val content = if (ImportJsonDepth.isAllowed(text)) runCatching { JsonParser.parseString(text) }.getOrNull() else null
                                if (content == null) {
                                    item.addProperty("contentAvailable", false); item.addProperty("errorCode", "invalid_json")
                                } else item.add("content", content)
                            }
                        }
                    }
                    add(key, item)
                }
            }
        }
    }

    fun screenshotPage(record: Record, offset: Int): JsonArray =
        screenshotPreviews(record, LegacyHistoryDocuments(context.contentResolver, record.tree), offset)

    private fun screenshotPreviews(record: Record, docs: LegacyHistoryDocuments, offset: Int): JsonArray {
        val result = JsonArray()
        val source = record.info?.get("screenshots")?.takeIf { it.isJsonArray }?.asJsonArray ?: return result
        require(offset in 0..source.size())
        source.drop(offset).take(8).forEachIndexed { localIndex, element ->
            val index = offset + localIndex
            if (!element.isJsonObject) return@forEachIndexed
            val obj = element.asJsonObject
            val name = obj.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return@forEachIndexed
            val filename = obj.get("file")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return@forEachIndexed
            val item = JsonObject().apply { addProperty("name", name.take(256)); addProperty("index", index) }
            val file = record.files.singleOrNull { it.name == filename && LegacyHistoryFormat.isSafeSegment(filename) && filename.endsWith(".png", true) }
            val preview = file?.let { runCatching {
                val (bytes, truncated) = docs.readPrefix(it, 8 * 1024 * 1024)
                require(!truncated)
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                require(bounds.outMimeType == "image/png" && bounds.outWidth > 0 && bounds.outHeight > 0 &&
                    bounds.outWidth.toLong() * bounds.outHeight <= 16_000_000L)
                val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 360) }
                val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
                try {
                    val scale = minOf(1.0, 360.0 / maxOf(bitmap.width, bitmap.height))
                    val small = android.graphics.Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * scale).toInt()),
                        maxOf(1, (bitmap.height * scale).toInt()), true)
                    try {
                        val out = java.io.ByteArrayOutputStream()
                        check(small.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out))
                        require(out.size() <= 512 * 1024)
                        android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
                    } finally { if (small !== bitmap) small.recycle() }
                } finally { bitmap.recycle() }
            }.getOrNull() }
            if (preview != null) item.addProperty("image", preview) else item.addProperty("unavailable", true)
            result.add(item)
        }
        return result
    }

    fun screenshot(record: Record, index: Int): android.graphics.Bitmap? {
        if (record.kind != "replay" || index < 0) return null
        val source = record.info?.get("screenshots")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (index >= source.size()) return null
        val entry = source[index]?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val name = entry.get("file")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return null
        if (!LegacyHistoryFormat.isSafeSegment(name) || !name.endsWith(".png", true)) return null
        val file = record.files.singleOrNull { it.name == name } ?: return null
        return runCatching {
            val (bytes, truncated) = LegacyHistoryDocuments(context.contentResolver, record.tree).readPrefix(file, 8 * 1024 * 1024)
            require(!truncated)
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outMimeType == "image/png" && bounds.outWidth > 0 && bounds.outHeight > 0 &&
                bounds.outWidth.toLong() * bounds.outHeight <= 16_000_000L)
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS = "legacy_history_tree"
        private const val KEY_TREE = "uri"
        private const val KEY_OWNED = "owned"
        private const val KEY_WRITE_OWNED = "write_owned"
        private const val KEY_WRITE_ENABLED = "write_enabled"
        private const val KEY_CHARSET = "charset"
        fun csvCharset(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CHARSET, "GBK") ?: "GBK"

        fun setCsvCharset(context: Context, value: String) {
            val normalized = java.nio.charset.Charset.forName(value.trim()).name()
            check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CHARSET, normalized).commit())
        }
        /** Persist write access only for the currently selected tree. */
        @Synchronized
        fun grantWrite(context: Context, uri: Uri) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            require(prefs.getString(KEY_TREE, null) == uri.toString()) { "Selected history directory changed" }
            val resolver = context.contentResolver
            val alreadyGranted = resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
            resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try {
                val owned = !alreadyGranted || prefs.getBoolean(KEY_WRITE_OWNED, false)
                check(prefs.edit().putBoolean(KEY_WRITE_OWNED, owned).putBoolean(KEY_WRITE_ENABLED, true).commit())
            } catch (error: Exception) {
                if (!alreadyGranted) runCatching { resolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                throw error
            }
        }
        @Synchronized
        fun setTree(context: Context, uri: Uri) {
            val resolver = context.contentResolver
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val previous = prefs.getString(KEY_TREE, null)?.let(Uri::parse)
            val previousOwned = prefs.getBoolean(KEY_OWNED, false)
            val previousWriteOwned = prefs.getBoolean(KEY_WRITE_OWNED, false)
            val alreadyGranted = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
            resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                val docs = LegacyHistoryDocuments(resolver, uri)
                val roots = docs.children(docs.rootId())
                require(roots.any { it.directory && (it.name == "replay" || it.name == "records") })
                val owned = !alreadyGranted || (previous == uri && previousOwned)
                val edit = prefs.edit().putString(KEY_TREE, uri.toString()).putBoolean(KEY_OWNED, owned)
                if (previous != uri) edit.remove(KEY_WRITE_OWNED).remove(KEY_WRITE_ENABLED)
                check(edit.commit())
            } catch (e: Exception) {
                if (!alreadyGranted) runCatching { resolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                throw e
            }
            if (previous != null && previous != uri && previousOwned) {
                runCatching { resolver.releasePersistableUriPermission(previous, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            if (previous != null && previous != uri && previousWriteOwned) {
                runCatching { resolver.releasePersistableUriPermission(previous, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            }
        }

        @Synchronized
        fun clearTree(context: Context) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val uri = prefs.getString(KEY_TREE, null)?.let(Uri::parse)
            val owned = prefs.getBoolean(KEY_OWNED, false)
            val writeOwned = prefs.getBoolean(KEY_WRITE_OWNED, false)
            check(prefs.edit().remove(KEY_TREE).remove(KEY_OWNED).remove(KEY_WRITE_OWNED).remove(KEY_WRITE_ENABLED).commit())
            if (uri != null && owned) runCatching {
                context.contentResolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (uri != null && writeOwned) runCatching {
                context.contentResolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        }
    }
}
