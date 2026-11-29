package com.alipay.pi.testing

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PostProcessSummaryCache @Inject constructor(
    @ApplicationContext context: Context
) {
    private val store = PersistentSummaryCache(
        File(context.filesDir, "test_postprocess/summary_cache.json")
    )

    suspend fun keyFor(logFile: File): String? = withContext(Dispatchers.IO) {
        if (!logFile.isFile) return@withContext null
        val digest = MessageDigest.getInstance("SHA-256")
        logFile.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun get(key: String): String? = withContext(Dispatchers.IO) { store.get(key) }

    suspend fun put(key: String, summary: String) = withContext(Dispatchers.IO) {
        store.put(key, summary)
    }
}

internal class PersistentSummaryCache(
    private val file: File,
    private val maxEntries: Int = 64
) {
    @Synchronized
    fun get(key: String): String? = readEntries().get(key)?.takeIf { it.isJsonPrimitive }?.asString

    @Synchronized
    fun put(key: String, summary: String) {
        val entries = readEntries()
        entries.remove(key)
        entries.addProperty(key, summary)
        while (entries.size() > maxEntries) {
            entries.entrySet().firstOrNull()?.key?.let(entries::remove) ?: break
        }
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(entries.toString())
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }

    private fun readEntries(): JsonObject {
        if (!file.isFile) return JsonObject()
        return runCatching {
            JsonParser.parseString(file.readText()).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull() ?: JsonObject()
    }
}
