package com.alipay.pi.cli

import android.content.Context
import android.os.Environment
import android.util.Base64
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Keeps large CLI results out of ordered-broadcast/Binder payloads. */
@Singleton
class HarnessArtifactStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        // The legacy compatibility envelope duplicates the JSON before Base64 and Binder encoding.
        private const val INLINE_LIMIT_BYTES = 32 * 1024
        private const val DATA_URI_PREFIX = "data:image/png;base64,"
    }

    data class Artifact(
        val relativePath: String,
        val byteSize: Long,
        val sha256: String,
        val mediaType: String
    )

    data class CleanupResult(val removedFiles: Int, val retainedFiles: Int)

    fun externalize(toolName: String, requestId: String, content: String): JsonElement {
        val parsed = runCatching { JsonParser.parseString(content) }.getOrNull()
        if (toolName == "phone_screenshot" && parsed?.isJsonObject == true) {
            val payload = parsed.asJsonObject.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            if (payload?.startsWith(DATA_URI_PREFIX) == true) {
                val bytes = Base64.decode(payload.removePrefix(DATA_URI_PREFIX), Base64.DEFAULT)
                val artifact = writeArtifact(requestId, "png", "image/png", bytes)
                return parsed.asJsonObject.deepCopy().apply {
                    remove("message")
                    add("artifact", artifactJson(artifact))
                }
            }
        }
        if (toolName == "export_screen_recording" && parsed?.isJsonObject == true) {
            val data = parsed.asJsonObject.getAsJsonObject("data")
            val sourcePath = data?.get("video_path")?.takeIf { it.isJsonPrimitive }?.asString
            if (sourcePath != null) {
                val source = requireManagedRecording(File(sourcePath))
                val artifact = writeFileArtifact(requestId, source, "mp4", "video/mp4")
                return parsed.asJsonObject.deepCopy().apply {
                    getAsJsonObject("data")?.remove("video_path")
                    add("artifact", artifactJson(artifact))
                }
            }
        }
        if (toolName == "phone_generate_barcode" && parsed?.isJsonObject == true) {
            val sourcePath = parsed.asJsonObject.get("file_path")?.takeIf { it.isJsonPrimitive }?.asString
            if (sourcePath != null) {
                val source = requireManagedGeneratedCode(File(sourcePath))
                val artifact = writeFileArtifact(requestId, source, "png", "image/png")
                return parsed.asJsonObject.deepCopy().apply {
                    remove("file_path")
                    add("artifact", artifactJson(artifact))
                }
            }
        }

        val mustExternalize = toolName == "phone_get_ui_tree" ||
            content.toByteArray(Charsets.UTF_8).size > INLINE_LIMIT_BYTES
        if (!mustExternalize) return parsed ?: com.google.gson.JsonPrimitive(content)

        val sanitized = HarnessEvidenceSanitizer.sanitizeTextEvidence(content).toByteArray(Charsets.UTF_8)
        val artifact = writeArtifact(requestId, "json", "application/json", sanitized)
        return JsonObject().apply {
            addProperty("externalized", true)
            addProperty("tool", toolName)
            add("artifact", artifactJson(artifact))
        }
    }

    fun sanitizeError(requestId: String, content: String): JsonElement =
        externalize("tool_error", requestId, HarnessEvidenceSanitizer.redactText(content))

    fun errorSummary(content: String): String {
        val redacted = HarnessEvidenceSanitizer.redactText(content)
        val parsed = runCatching { JsonParser.parseString(redacted) }.getOrNull()
        val summary = parsed?.takeIf { it.isJsonObject }?.asJsonObject?.let { error ->
            listOf("message", "error", "reason")
                .firstNotNullOfOrNull { key ->
                    error.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                }
        } ?: redacted
        return summary.replace('\r', ' ').replace('\n', ' ').take(512)
    }

    fun cleanup(runIds: List<String>, requestIds: List<String>, olderThanMs: Long): CleanupResult {
        val root = File(context.cacheDir, "harness_exports")
        if (!root.isDirectory) return CleanupResult(0, 0)
        val selected = mutableSetOf<File>()
        runIds.forEach { selected += File(root, "run-${safeName(it)}.zip") }
        val artifacts = File(root, "artifacts")
        requestIds.forEach { requestId ->
            artifacts.listFiles()?.filter { it.nameWithoutExtension == safeName(requestId) }?.let(selected::addAll)
        }
        if (runIds.isEmpty() && requestIds.isEmpty()) {
            val cutoff = System.currentTimeMillis() - olderThanMs.coerceAtLeast(60_000L)
            root.walkTopDown().filter { it.isFile && it.lastModified() < cutoff }.forEach(selected::add)
        }
        val removed = selected.count { it.isFile && it.delete() }
        root.walkBottomUp().filter { it.isDirectory && it != root && it.list().isNullOrEmpty() }.forEach { it.delete() }
        return CleanupResult(removed, root.walkTopDown().count { it.isFile })
    }

    private fun writeArtifact(
        requestId: String,
        extension: String,
        mediaType: String,
        bytes: ByteArray
    ): Artifact {
        val exportDir = File(context.cacheDir, "harness_exports/artifacts").apply { mkdirs() }
        val file = File(exportDir, "${safeName(requestId)}.$extension")
        val temporary = File.createTempFile("${safeName(requestId)}-", ".tmp", exportDir)
        temporary.writeBytes(bytes)
        if (file.exists() && !file.delete()) error("Cannot replace CLI artifact")
        if (!temporary.renameTo(file)) {
            temporary.copyTo(file, overwrite = true)
            temporary.delete()
        }
        return Artifact(
            relativePath = file.relativeTo(context.cacheDir).invariantSeparatorsPath,
            byteSize = file.length(),
            sha256 = sha256(bytes),
            mediaType = mediaType
        )
    }

    private fun writeFileArtifact(
        requestId: String,
        source: File,
        extension: String,
        mediaType: String
    ): Artifact {
        val exportDir = File(context.cacheDir, "harness_exports/artifacts").apply { mkdirs() }
        val file = File(exportDir, "${safeName(requestId)}.$extension")
        val temporary = File.createTempFile("${safeName(requestId)}-", ".tmp", exportDir)
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            temporary.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                }
            }
        }
        if (file.exists() && !file.delete()) error("Cannot replace CLI artifact")
        if (!temporary.renameTo(file)) {
            temporary.copyTo(file, overwrite = true)
            temporary.delete()
        }
        return Artifact(
            relativePath = file.relativeTo(context.cacheDir).invariantSeparatorsPath,
            byteSize = file.length(),
            sha256 = digest.digest().joinToString("") { "%02x".format(it) },
            mediaType = mediaType
        )
    }

    private fun requireManagedRecording(source: File): File {
        val candidate = source.canonicalFile
        val roots = listOfNotNull(
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { File(it, "screen-recordings") },
            File(context.filesDir, "screen_recordings/videos")
        ).map { it.canonicalFile }
        require(candidate.isFile && roots.any { candidate.path.startsWith(it.path + File.separator) }) {
            "Screen recording artifact is outside app-owned storage"
        }
        return candidate
    }

    private fun requireManagedGeneratedCode(source: File): File {
        val candidate = source.canonicalFile
        val root = File(context.filesDir, "generated_codes").canonicalFile
        require(candidate.isFile && candidate.path.startsWith(root.path + File.separator)) {
            "Generated code artifact is outside app-owned storage"
        }
        return candidate
    }

    private fun artifactJson(artifact: Artifact): JsonObject = JsonObject().apply {
        addProperty("relative_path", artifact.relativePath)
        addProperty("byte_size", artifact.byteSize)
        addProperty("sha256", artifact.sha256)
        addProperty("media_type", artifact.mediaType)
    }

    private fun safeName(value: String): String = value.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
}
