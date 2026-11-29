package com.alipay.pi.cli

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import com.alipay.pi.testing.ManagedHarnessImportReader
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Bounded, process-local staging accessed only through the DUMP-protected CLI receiver. */
@Singleton
class HarnessImportStager @Inject constructor(@param:ApplicationContext private val context: Context) {
    class StageError(val code: String, message: String) : IllegalArgumentException(message)
    private data class Session(val uploadId: String, val size: Int, val sha256: String, val bytes: ByteArrayOutputStream = ByteArrayOutputStream())
    private data class Finished(val uploadId: String, val size: Int, val sha256: String, val path: String)
    private val sessions = LinkedHashMap<String, Session>()
    private val finished = LinkedHashMap<String, Finished>(64, 0.75f, true)
    private val uploadIds = HashMap<String, String>()

    @Synchronized
    fun execute(command: JsonObject): JsonObject = when (string(command, "action")) {
        "begin" -> begin(command)
        "append" -> append(command)
        "commit" -> commit(command)
        "abort" -> abort(command)
        else -> throw StageError("invalid_action", "Unknown staging action")
    }

    private fun begin(command: JsonObject): JsonObject {
        val uploadId = string(command, "uploadId")
        if (!UPLOAD_ID.matches(uploadId)) throw StageError("invalid_upload_id", "Invalid upload ID")
        val size = integer(command, "sizeBytes")
        if (size !in 1..ManagedHarnessImportReader.MAX_BYTES) throw StageError("invalid_size", "Invalid import size")
        val digest = string(command, "sha256")
        if (!DIGEST.matches(digest)) throw StageError("invalid_sha256", "Invalid SHA-256")
        uploadIds[uploadId]?.let { id ->
            sessions[id]?.let { current ->
                if (current.size != size || current.sha256 != digest) throw StageError("upload_id_conflict", "Upload ID has different content")
                return JsonObject().apply {
                    addProperty("stageId", id); addProperty("offset", current.bytes.size()); addProperty("sizeBytes", size)
                }
            }
            finished[id]?.let { current ->
                if (current.size != size || current.sha256 != digest) throw StageError("upload_id_conflict", "Upload ID has different content")
                return finishedResult(id, current).apply { addProperty("offset", current.size); addProperty("committed", true) }
            }
        }
        if (sessions.size >= MAX_SESSIONS || sessions.values.sumOf { it.size.toLong() } + size > MAX_RESERVED_BYTES) {
            throw StageError("staging_busy", "Import staging capacity is occupied")
        }
        val id = UUID.randomUUID().toString()
        sessions[id] = Session(uploadId, size, digest)
        uploadIds[uploadId] = id
        return JsonObject().apply { addProperty("stageId", id); addProperty("offset", 0); addProperty("sizeBytes", size) }
    }

    private fun append(command: JsonObject): JsonObject {
        val id = id(command)
        val session = sessions[id] ?: throw StageError("stage_not_found", "Import staging session was not found")
        val offset = integer(command, "offset")
        val encoded = string(command, "data")
        if (encoded.length !in 4..MAX_ENCODED_CHUNK || !BASE64.matches(encoded)) {
            throw StageError("invalid_chunk", "Invalid import chunk")
        }
        val bytes = try { Base64.decode(encoded, Base64.NO_WRAP) }
        catch (_: IllegalArgumentException) { throw StageError("invalid_chunk", "Invalid import chunk") }
        if (bytes.isEmpty() || bytes.size > MAX_CHUNK_BYTES || Base64.encodeToString(bytes, Base64.NO_WRAP) != encoded) {
            throw StageError("invalid_chunk", "Invalid import chunk")
        }
        val current = session.bytes.size()
        if (offset < current) {
            if (offset < 0 || bytes.size > current - offset ||
                !session.bytes.toByteArray().regionMatches(offset, bytes)) {
                throw StageError("chunk_conflict", "Chunk does not match staged content")
            }
        } else {
            if (offset != current || bytes.size > session.size - current) throw StageError("invalid_offset", "Unexpected chunk offset")
            session.bytes.write(bytes)
        }
        return JsonObject().apply { addProperty("stageId", id); addProperty("offset", session.bytes.size()) }
    }

    private fun commit(command: JsonObject): JsonObject {
        val id = id(command)
        finished[id]?.let { return finishedResult(id, it) }
        val session = sessions[id] ?: throw StageError("stage_not_found", "Import staging session was not found")
        val bytes = session.bytes.toByteArray()
        if (bytes.size != session.size) throw StageError("incomplete_stage", "Import staging is incomplete")
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (!MessageDigest.isEqual(digest.toByteArray(Charsets.US_ASCII), session.sha256.toByteArray(Charsets.US_ASCII))) {
            throw StageError("sha256_mismatch", "Import staging digest does not match")
        }
        val root = context.getExternalFilesDir("harness-import")?.canonicalFile
            ?: throw StageError("storage_unavailable", "Import storage is unavailable")
        val file = File(root, "staged-$id.json")
        var created: android.system.StructStat? = null
        try {
            // Code security: O_EXCL and O_NOFOLLOW prevent overwriting or following another file.
            val fd = Os.open(file.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
                OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 384)
            created = Os.fstat(fd)
            FileOutputStream(fd).use { output ->
                output.write(bytes)
                output.fd.sync()
                val actual = Os.fstat(output.fd)
                val entry = Os.lstat(file.path)
                if (!OsConstants.S_ISREG(entry.st_mode) || actual.st_dev != entry.st_dev || actual.st_ino != entry.st_ino ||
                    context.getExternalFilesDir("harness-import")?.canonicalFile != root) {
                    throw StageError("storage_changed", "Import storage changed during staging")
                }
            }
            val completed = Finished(session.uploadId, session.size, session.sha256, file.path)
            sessions.remove(id)
            finished[id] = completed
            while (finished.size > 64) {
                val oldest = finished.entries.first()
                uploadIds.remove(oldest.value.uploadId)
                finished.remove(oldest.key)
            }
            return finishedResult(id, completed)
        } catch (error: Exception) {
            // Only an entry still proven to be the file we created may be removed.
            created?.let { actual ->
                runCatching {
                    val entry = Os.lstat(file.path)
                    if (actual.st_dev == entry.st_dev && actual.st_ino == entry.st_ino) file.delete()
                }
            }
            if (error is StageError) throw error
            throw StageError("staging_write_failed", "Unable to write the staged import")
        }
    }

    private fun abort(command: JsonObject): JsonObject {
        val id = id(command)
        if (finished.containsKey(id)) throw StageError("stage_committed", "Committed files cannot be aborted")
        val removed = sessions.remove(id) ?: throw StageError("stage_not_found", "Import staging session was not found")
        uploadIds.remove(removed.uploadId)
        return JsonObject().apply { addProperty("stageId", id); addProperty("aborted", true) }
    }

    private fun finishedResult(id: String, result: Finished) = JsonObject().apply {
        addProperty("stageId", id); addProperty("path", result.path); addProperty("sizeBytes", result.size)
        addProperty("sha256", result.sha256); addProperty("sourceRetained", true)
    }

    private fun id(command: JsonObject): String {
        val value = string(command, "stageId")
        if (!STAGE_ID.matches(value)) throw StageError("invalid_stage_id", "Invalid staging session ID")
        return value
    }

    private fun string(command: JsonObject, key: String): String = command.get(key)?.takeIf {
        it.isJsonPrimitive && it.asJsonPrimitive.isString
    }?.asString ?: throw StageError("invalid_argument", "Missing or invalid $key")

    private fun integer(command: JsonObject, key: String): Int = try {
        val value = command.get(key)
        if (value?.isJsonPrimitive != true || !value.asJsonPrimitive.isNumber) throw IllegalArgumentException()
        value.asBigDecimal.intValueExact()
    } catch (_: Exception) { throw StageError("invalid_argument", "Missing or invalid $key") }

    private fun ByteArray.regionMatches(offset: Int, expected: ByteArray): Boolean {
        for (index in expected.indices) if (this[offset + index] != expected[index]) return false
        return true
    }

    companion object {
        private const val MAX_SESSIONS = 4
        private const val MAX_RESERVED_BYTES = 8L * 1024 * 1024
        private const val MAX_CHUNK_BYTES = 48 * 1024
        private const val MAX_ENCODED_CHUNK = MAX_CHUNK_BYTES * 4 / 3
        private val DIGEST = Regex("^[0-9a-f]{64}$")
        private val STAGE_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val UPLOAD_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        private val BASE64 = Regex("^[A-Za-z0-9+/]*={0,2}$")
    }
}
