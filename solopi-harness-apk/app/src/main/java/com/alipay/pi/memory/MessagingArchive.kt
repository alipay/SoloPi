package com.alipay.pi.memory

import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.MessagingArchiveEntity
import com.alipay.pi.data.security.KeystoreStringCipher
import com.alipay.pi.wechat.WechatReplyRule
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

internal enum class MessagingRecordKind { INCOMING, OBSERVED_OUTGOING, REPLY_SUBMITTED, REPLY_CONFIRMED }

internal class MessagingRecord(
    val sequence: Long,
    val packageName: String,
    val bindingId: String,
    val contactName: String,
    val occurredAt: Long,
    val kind: MessagingRecordKind,
    val text: String,
) {
    override fun toString() = "MessagingRecord(redacted)"
}

internal data class MessagingArchiveContact(val packageName: String, val bindingId: String, val name: String)

@Singleton
class MessagingArchive @Inject constructor(database: AppDatabase, private val gson: Gson) {
    private data class Payload(val contactName: String, val text: String)

    private val dao = database.messagingArchiveDao()
    private val cipher = KeystoreStringCipher("solopi_messaging_archive_v1")

    fun observeCount(agentId: String) = dao.observeCount(agentId)

    internal suspend fun record(rule: WechatReplyRule, sourceId: String, occurredAt: Long, kind: MessagingRecordKind, text: String) =
        withContext(Dispatchers.IO) {
            require(occurredAt > 0 && sourceId.isNotBlank() && text.isNotBlank() && text.length <= 8_000)
            val id = messagingDigest(rule.agentId, rule.id, kind.name, sourceId)
            val entry = MessagingArchiveEntity(eventId = id, agentId = rule.agentId, packageName = rule.appPackage,
                bindingId = rule.id, occurredAt = occurredAt, kind = kind.name, payload = "")
            dao.insert(entry.copy(payload = cipher.encrypt(associatedData(entry), gson.toJson(Payload(rule.displayName, text)))))
        }

    internal suspend fun contacts(agentId: String): List<MessagingArchiveContact> = withContext(Dispatchers.IO) {
        dao.contacts(agentId).mapNotNull(::decode).map {
            MessagingArchiveContact(it.packageName, it.bindingId, it.contactName)
        }
    }

    internal suspend fun page(agentId: String, before: Long, packageName: String?, bindingId: String?, query: String,
                              limit: Int = 40): List<MessagingRecord> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MessagingRecord>()
        var cursor = before
        while (results.size < limit) {
            ensureActive()
            val rows = dao.page(agentId, cursor, packageName, bindingId, 64)
            if (rows.isEmpty()) break
            rows.asSequence().mapNotNull(::decode)
                .filter { query.isBlank() || it.text.contains(query, true) || it.contactName.contains(query, true) }
                .take(limit - results.size).toCollection(results)
            cursor = rows.last().sequence
        }
        results
    }

    internal suspend fun search(agentId: String, query: String, excludeText: String): List<KnowledgeMatch> = withContext(Dispatchers.IO) {
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return@withContext emptyList()
        val queryTerms = MemorySearchIndex.searchTerms(normalized)
        val best = mutableListOf<Pair<MessagingRecord, Int>>()
        var cursor = Long.MAX_VALUE
        while (true) {
            ensureActive()
            val rows = dao.page(agentId, cursor, null, null, 64)
            if (rows.isEmpty()) break
            for (row in rows) {
                val record = decode(row) ?: continue
                if (record.text == excludeText) continue
                val text = record.text.lowercase(Locale.ROOT)
                val phrase = normalized.length <= 80 && normalized in text
                val overlap = if (queryTerms.isEmpty()) 0 else MemorySearchIndex.searchTerms(text).count { it in queryTerms }
                if (!phrase && overlap < minOf(2, queryTerms.size).coerceAtLeast(1)) continue
                best.add(record to (overlap + if (phrase) 4 else 0))
            }
            best.sortWith(compareByDescending<Pair<MessagingRecord, Int>> { it.second }.thenByDescending { it.first.sequence })
            if (best.size > 5) best.subList(5, best.size).clear()
            cursor = rows.last().sequence
        }
        best.map { (entry, _) ->
            KnowledgeMatch("chat-${entry.sequence}", "Chat history (${entry.packageName})",
                entry.text.take(1_200))
        }
    }

    suspend fun delete(agentId: String, sequence: Long): Boolean = dao.delete(agentId, sequence) != 0

    private fun associatedData(entry: MessagingArchiveEntity) = messagingDigest(entry.eventId, entry.agentId,
        entry.packageName, entry.bindingId, entry.occurredAt.toString(), entry.kind)

    private fun decode(entry: MessagingArchiveEntity): MessagingRecord? {
        val payload = cipher.decrypt(associatedData(entry), entry.payload) ?: return null
        return runCatching {
            val value = gson.fromJson(payload, Payload::class.java)
            MessagingRecord(entry.sequence, entry.packageName, entry.bindingId, value.contactName,
                entry.occurredAt, MessagingRecordKind.valueOf(entry.kind), value.text)
        }.getOrNull()
    }
}

internal fun messagingDigest(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    parts.forEach {
        val bytes = it.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
