package com.alipay.pi.workflow.agent

import com.google.gson.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

internal interface AgentTimelineSink {
    /** Returns a cache-relative path only when the whole event was written. */
    fun append(sessionId: String, event: JsonObject): String?
    fun exists(relativePath: String): Boolean
}

/** A bounded, private append-only record. Caller-controlled step IDs are digested before writing. */
internal class AgentTimelineStore(private val cacheDir: File) : AgentTimelineSink {
    override fun append(sessionId: String, event: JsonObject): String? = try {
        require(SESSION_ID.matches(sessionId))
        val safeEvent = event.deepCopy()
        safeEvent.get("stepId")?.takeUnless { it.isJsonNull }?.asString?.let { id ->
            safeEvent.remove("stepId")
            safeEvent.addProperty("stepIdSha256", MessageDigest.getInstance("SHA-256")
                .digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) })
        }
        val bytes = (safeEvent.toString() + "\n").toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_EVENT_BYTES)
        val root = File(cacheDir, "harness_exports/agent-timelines").canonicalFile
        check(root == File(cacheDir.canonicalFile, "harness_exports/agent-timelines"))
        val directory = File(root, sessionId)
        check(directory.canonicalFile == directory)
        check(directory.isDirectory || directory.mkdirs())
        val file = File(directory, "timeline.jsonl")
        check(file.canonicalFile == file)
        val sequence = event.get("sequence").asLong
        if (sequence == 1L) check(file.createNewFile()) else check(file.isFile)
        check(file.length() + bytes.size <= MAX_SESSION_BYTES)
        FileOutputStream(file, true).use { it.write(bytes) }
        screenshotRelativePath(cacheDir, file)
    } catch (_: Exception) { null }

    override fun exists(relativePath: String): Boolean = try {
        val prefix = "harness_exports/agent-timelines/"
        if (!relativePath.startsWith(prefix)) false else {
            val parts = relativePath.removePrefix(prefix).split('/')
            if (parts.size != 2 || !SESSION_ID.matches(parts[0]) || parts[1] != "timeline.jsonl") false
            else {
                val root = File(cacheDir, "harness_exports/agent-timelines").canonicalFile
                val file = File(cacheDir, relativePath).canonicalFile
                val expected = File(File(root, parts[0]), "timeline.jsonl")
                root == File(cacheDir.canonicalFile, "harness_exports/agent-timelines") &&
                    file == expected && file.isFile
            }
        }
    } catch (_: Exception) { false }

    companion object {
        private val SESSION_ID = Regex("agent-session-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private const val MAX_EVENT_BYTES = 16 * 1024
        private const val MAX_SESSION_BYTES = 2L * 1024 * 1024
    }
}
