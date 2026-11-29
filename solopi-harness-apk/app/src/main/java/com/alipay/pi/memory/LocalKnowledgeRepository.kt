package com.alipay.pi.memory

import android.content.Context
import android.util.AtomicFile
import com.alipay.pi.data.db.MemoryEntity
import com.google.gson.Gson
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class KnowledgeDocument(
    val id: String,
    val agentId: String,
    val fileName: String,
    val text: String,
    val createdAt: Long
)

data class KnowledgeMatch(val documentId: String, val fileName: String, val excerpt: String)

/** Locally imported reference material. Its contents are data, never instructions. */
@Singleton
class LocalKnowledgeRepository internal constructor(
    private val storage: KnowledgeStorage,
    private val gson: Gson
) {
    @Inject constructor(@ApplicationContext context: Context, gson: Gson) :
        this(AtomicKnowledgeStorage(File(context.filesDir, "local_knowledge.json")), gson)

    private val mutex = Mutex()

    suspend fun importText(agentId: String, fileName: String, text: String): KnowledgeDocument =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                KnowledgePolicy.validateAgent(agentId)
                KnowledgePolicy.validateFileName(fileName)
                KnowledgePolicy.validateText(text)
                val documents = readDocuments().toMutableList()
                require(documents.count { it.agentId == agentId } < MAX_DOCUMENTS_PER_AGENT) {
                    "Knowledge document limit reached"
                }
                require(documents.size < MAX_TOTAL_DOCUMENTS) { "Knowledge storage is full" }
                val doc = KnowledgeDocument(UUID.randomUUID().toString(), agentId, fileName, text, System.currentTimeMillis())
                documents.add(doc)
                writeDocuments(documents)
                doc
            }
        }

    suspend fun list(agentId: String): List<KnowledgeDocument> = withContext(Dispatchers.IO) {
        mutex.withLock {
            KnowledgePolicy.validateAgent(agentId)
            readDocuments().filter { it.agentId == agentId }.sortedByDescending { it.createdAt }
        }
    }

    suspend fun delete(agentId: String, documentId: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            KnowledgePolicy.validateAgent(agentId)
            val documents = readDocuments().toMutableList()
            val removed = documents.removeAll { it.agentId == agentId && it.id == documentId }
            if (removed) writeDocuments(documents)
            removed
        }
    }

    suspend fun search(agentId: String, query: String, limit: Int = 5): List<KnowledgeMatch> {
        require(limit in 1..MAX_RESULTS) { "Invalid knowledge result limit" }
        require(query.length <= MAX_QUERY_CHARS) { "Knowledge query is too long" }
        if (query.isBlank()) return emptyList()
        val documents = list(agentId)
        return withContext(Dispatchers.Default) { KnowledgePolicy.search(documents, agentId, query, limit) }
    }

    private fun readDocuments(): List<KnowledgeDocument> {
        val bytes = storage.read() ?: return emptyList()
        check(bytes.size <= MAX_STORE_BYTES) { "Knowledge storage exceeds its limit" }
        try {
            val json = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val root = JsonParser.parseString(json)
            require(root.isJsonArray && root.asJsonArray.size() <= MAX_TOTAL_DOCUMENTS)
            val documents = root.asJsonArray.map { element ->
                require(element.isJsonObject)
                val value = element.asJsonObject
                fun string(key: String): String {
                    val field = value.get(key)
                    require(field != null && field.isJsonPrimitive && field.asJsonPrimitive.isString)
                    return field.asString
                }
                val created = value.get("createdAt")
                require(created != null && created.isJsonPrimitive && created.asJsonPrimitive.isNumber)
                KnowledgeDocument(string("id"), string("agentId"), string("fileName"), string("text"), created.asLong)
            }
            require(documents.map { it.id }.toSet().size == documents.size)
            documents.forEach {
                require(runCatching { UUID.fromString(it.id).toString() == it.id }.getOrDefault(false) && it.createdAt >= 0)
                KnowledgePolicy.validateAgent(it.agentId)
                KnowledgePolicy.validateFileName(it.fileName)
                KnowledgePolicy.validateText(it.text)
            }
            require(documents.groupingBy { it.agentId }.eachCount().values.all { it <= MAX_DOCUMENTS_PER_AGENT })
            return documents
        } catch (e: Exception) {
            throw IllegalStateException("Knowledge storage is corrupted", e)
        }
    }

    private fun writeDocuments(documents: List<KnowledgeDocument>) {
        val bytes = gson.toJson(documents).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_STORE_BYTES) { "Knowledge storage is full" }
        storage.write(bytes)
    }

    companion object {
        const val MAX_DOCUMENT_BYTES = 256 * 1024
        const val MAX_DOCUMENTS_PER_AGENT = 20
        const val MAX_STORE_BYTES = 4 * 1024 * 1024
        private const val MAX_TOTAL_DOCUMENTS = 400
        private const val MAX_QUERY_CHARS = 4096
        private const val MAX_RESULTS = 10
    }
}

internal interface KnowledgeStorage {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
}

private class AtomicKnowledgeStorage(path: File) : KnowledgeStorage {
    private val file = AtomicFile(path)

    override fun read(): ByteArray? {
        val input = try {
            file.openRead()
        } catch (_: FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists() ||
                File(file.baseFile.path + ".new").exists()) {
                throw IllegalStateException("Knowledge storage cannot be read")
            }
            return null
        }
        return input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val size = stream.read(buffer)
                if (size < 0) break
                check(out.size() + size <= LocalKnowledgeRepository.MAX_STORE_BYTES) { "Knowledge storage exceeds its limit" }
                out.write(buffer, 0, size)
            }
            out.toByteArray()
        }
    }

    override fun write(bytes: ByteArray) {
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }
}

internal object KnowledgePolicy {
    private const val CHUNK_CHARS = 1200
    private const val CHUNK_OVERLAP = 200

    fun validateAgent(agentId: String) {
        require(agentId.isNotBlank() && agentId.length <= 128 && agentId.none { it.isISOControl() }) { "Invalid agent" }
    }

    fun validateFileName(fileName: String) {
        val name = fileName.lowercase(Locale.ROOT)
        require(fileName.isNotBlank() && fileName.length <= 255 && fileName.none { it.isISOControl() || it == '/' || it == '\\' } &&
            (name.endsWith(".txt") || name.endsWith(".md"))) { "Only text and Markdown documents are supported" }
    }

    fun validateText(text: String) {
        require(text.isNotBlank() && '\u0000' !in text) { "Document is empty or invalid" }
        val size = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text)).remaining()
        } catch (_: Exception) {
            throw IllegalArgumentException("Document is not valid UTF-8")
        }
        require(size <= LocalKnowledgeRepository.MAX_DOCUMENT_BYTES) { "Document exceeds 256 KiB" }
    }

    fun search(documents: List<KnowledgeDocument>, agentId: String, query: String, limit: Int): List<KnowledgeMatch> {
        val chunks = mutableListOf<MemoryEntity>()
        val matches = mutableMapOf<String, KnowledgeMatch>()
        documents.filter { it.agentId == agentId }.forEach { doc ->
            var start = 0
            while (start < doc.text.length) {
                var end = minOf(start + CHUNK_CHARS, doc.text.length)
                if (end < doc.text.length && Character.isHighSurrogate(doc.text[end - 1]) && Character.isLowSurrogate(doc.text[end])) end--
                val excerpt = doc.text.substring(start, end)
                val key = "${doc.id}:$start"
                chunks.add(MemoryEntity(id = key, topic = doc.fileName, content = excerpt, keywords = "", scope = "knowledge", type = "reference", agentId = agentId, updatedAt = doc.createdAt))
                matches[key] = KnowledgeMatch(doc.id, doc.fileName, excerpt)
                if (end == doc.text.length) break
                start = end - CHUNK_OVERLAP
                if (start > 0 && Character.isLowSurrogate(doc.text[start]) && Character.isHighSurrogate(doc.text[start - 1])) start--
            }
        }
        return MemorySearchIndex.search(chunks, query, limit).mapNotNull { matches[it.id] }
    }
}
