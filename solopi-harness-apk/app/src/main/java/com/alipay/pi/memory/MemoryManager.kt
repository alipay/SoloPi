package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryDao
import com.alipay.pi.data.db.MemoryEntity
import com.alipay.pi.data.db.MemorySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

class MemoryManager internal constructor(
    private val memoryDao: MemoryDao,
    private val codec: MemoryRecordCodec
) {
    private val lock = Mutex()
    @Volatile private var undoEpoch = 0L
    internal val clearanceRevision: Long get() = undoEpoch
    private val _memoryChanged = MutableStateFlow(0L)
    val memoryChanged = _memoryChanged.asStateFlow()

    private fun notifyChanged() {
        _memoryChanged.value++
    }

    suspend fun upsert(
        topic: String,
        content: String,
        scope: String = "user",
        keywords: String = "",
        type: String = "reference",
        agentId: String = "default"
    ) = lock.withLock {
        val existing = readForWrite(agentId).firstOrNull { !it.pending && it.topic == topic }
        val record = (existing ?: MemoryEntity(topic = topic, content = content, scope = scope, keywords = keywords,
            type = type, agentId = agentId)).copy(
            content = content, keywords = keywords, scope = scope, type = type, updatedAt = versionAfter(existing)
        )
        record.source = existing?.source?.copy(quote = null)
        store(record)
    }

    /** Management UI is a direct user action. It may edit an old entry without a chat quote. */
    suspend fun update(memory: MemoryEntity) = lock.withLock {
        val current = getById(memory.id)?.takeIf { it.agentId == memory.agentId && it.updatedAt == memory.updatedAt }
            ?: return@withLock false
        store(current.copy(topic = memory.topic, content = memory.content, keywords = memory.keywords,
            scope = memory.scope, type = memory.type, updatedAt = versionAfter(current)).also {
            it.source = current.source?.copy(quote = null)
        })
        true
    }

    internal suspend fun saveFromChat(
        agentId: String,
        topic: String,
        content: String,
        keywords: String,
        kind: String,
        scope: String,
        source: MemorySource,
        expected: MemoryEntity? = null,
        replaceTopic: Boolean = false,
        allowed: suspend () -> Boolean
    ): MemoryChange? = lock.withLock {
        val records = readForWrite(agentId)
        val sameTopic = records.firstOrNull { !it.pending && it.topic.equals(topic, ignoreCase = true) }
        val existing = when {
            expected != null -> records.firstOrNull { it.id == expected.id && it.updatedAt == expected.updatedAt }
                ?: return@withLock null
            replaceTopic && sameTopic != null -> sameTopic.takeIf {
                (it.type == kind && MemoryWriteRules.identifies(it, source.quote.orEmpty())) || it.topic == "user_timezone"
            } ?: return@withLock null
            replaceTopic -> null
            sameTopic != null -> return@withLock null
            else -> null
        }
        if (existing == null && records.size >= 500) return@withLock null
        val nextKind = if (existing?.type == "procedure") "procedure" else kind
        val pending = nextKind == "procedure"
        val validTarget = existing?.takeIf { it.pending == pending || pending }
        if (existing != null && validTarget == null) return@withLock null
        if (records.any { it.id != existing?.id && it.type == nextKind && (it.pending == pending || !pending) &&
                MemoryWriteRules.normalize(it.content).equals(MemoryWriteRules.normalize(content), ignoreCase = true) }) {
            return@withLock null
        }
        if (validTarget?.let { it.content == content && it.keywords == keywords && it.type == nextKind } == true) return@withLock null
        val replaces = validTarget?.takeIf { pending && !it.pending }
        if (replaces != null && records.any { it.pending && it.replacesId == replaces.id }) return@withLock null
        val before = validTarget.takeIf { replaces == null }
        val record = (before ?: MemoryEntity(topic = topic, content = content, keywords = keywords, scope = scope,
            type = nextKind, agentId = agentId)).copy(
            topic = validTarget?.topic ?: topic, content = content, keywords = keywords, scope = validTarget?.scope ?: scope,
            type = nextKind, pending = pending, pinned = validTarget?.pinned ?: false,
            replacesId = replaces?.id ?: before?.replacesId, replacesVersion = replaces?.updatedAt ?: before?.replacesVersion,
            updatedAt = versionAfter(validTarget)
        ).also { it.source = source }
        val encoded = codec.encode(record)
        if (!allowed()) return@withLock null
        memoryDao.upsert(encoded)
        notifyChanged()
        MemoryChange(before, record, undoEpoch)
    }

    internal suspend fun forgetFromChat(
        expected: MemoryEntity,
        allowed: suspend () -> Boolean
    ): MemoryChange? = lock.withLock {
        val current = getById(expected.id)?.takeIf { it.agentId == expected.agentId && it.updatedAt == expected.updatedAt }
            ?: return@withLock null
        if (!allowed()) return@withLock null
        memoryDao.deleteForAgent(current.id, current.agentId)
        notifyChanged()
        MemoryChange(current, null, undoEpoch)
    }

    suspend fun approve(id: String, expectedVersion: Long): Boolean = lock.withLock {
        val current = getById(id)?.takeIf { it.pending && it.updatedAt == expectedVersion } ?: return@withLock false
        val previous = current.replacesId?.let { previousId ->
            getById(previousId)?.takeIf { it.agentId == current.agentId && !it.pending && it.updatedAt == current.replacesVersion }
                ?: return@withLock false
        }
        val approved = current.copy(pending = false, pinned = previous?.pinned ?: current.pinned,
            replacesId = null, replacesVersion = null, updatedAt = versionAfter(current)).also { it.source = current.source }
        val encoded = codec.encode(approved)
        if (previous == null) memoryDao.upsert(encoded) else memoryDao.approveRevision(encoded, previous.id)
        notifyChanged()
        true
    }

    suspend fun discardPending(id: String, expectedVersion: Long): Boolean = lock.withLock {
        val current = getById(id)?.takeIf { it.pending && it.updatedAt == expectedVersion } ?: return@withLock false
        memoryDao.deleteForAgent(id, current.agentId)
        notifyChanged()
        true
    }

    suspend fun setPinned(id: String, pinned: Boolean) = lock.withLock {
        val current = getById(id)?.takeUnless { it.pending || it.pinned == pinned } ?: return@withLock
        store(current.copy(pinned = pinned).also { it.source = current.source })
    }

    internal suspend fun undo(change: MemoryChange): Boolean = lock.withLock {
        if (change.epoch != undoEpoch) return@withLock false
        val record = change.latest
        val raw = memoryDao.getById(record.id)
        val current = raw?.let { codec.decode(it) }
        val expected = change.after
        val before = change.before
        if (expected == null) {
            if (raw != null || readForWrite(record.agentId).any { !it.pending && it.topic.equals(record.topic, true) }) {
                return@withLock false
            }
        } else if (current == null || current.agentId != expected.agentId || current.updatedAt != expected.updatedAt) {
            return@withLock false
        }
        if (before == null) {
            memoryDao.deleteForAgent(record.id, record.agentId)
            notifyChanged()
        } else {
            store(before.copy(pinned = current?.pinned ?: before.pinned, updatedAt = versionAfter(record)).also { it.source = before.source })
        }
        true
    }

    suspend fun search(query: String, agentId: String = "default", maxResults: Int = 5): List<MemoryEntity> =
        rank(listAll(agentId).filterNot { it.pending }, query, maxResults)

    /** Legacy default entries may supplement interactive chat. Newly learned default entries stay private to default. */
    suspend fun searchWithShared(query: String, agentId: String, maxResults: Int = 5): List<MemoryEntity> {
        if (maxResults <= 0) return emptyList()
        val own = listAll(agentId).filterNot { it.pending }
        val ownResults = rank(own, query, maxResults)
        if (agentId == "default" || ownResults.size >= maxResults) return ownResults
        return ownResults + rank(shared(own), query, maxResults - ownResults.size)
    }

    internal suspend fun chatContext(query: String, agentId: String): String {
        val own = listAll(agentId).filterNot { it.pending }
        val legacy = if (agentId == "default") emptyList() else rank(shared(own), query, 5)
        return withContext(Dispatchers.Default) { ChatMemoryContext.build(own, legacy, query) }
    }

    private suspend fun shared(own: List<MemoryEntity>): List<MemoryEntity> {
        val topics = own.map { it.topic.lowercase(Locale.ROOT) }.toSet()
        return listAll("default").filter { !it.pending && it.source == null && it.topic.lowercase(Locale.ROOT) !in topics }
    }

    suspend fun searchGlobal(keyword: String, maxResults: Int = 50): List<MemoryEntity> =
        rank(listAllAgents(), keyword, maxResults)

    private suspend fun rank(records: List<MemoryEntity>, query: String, maxResults: Int): List<MemoryEntity> =
        withContext(Dispatchers.Default) { MemorySearchIndex.search(records, query, maxResults) }

    suspend fun delete(id: String) = lock.withLock {
        memoryDao.delete(id)
        notifyChanged()
    }
    suspend fun deleteForAgent(id: String, agentId: String) = lock.withLock {
        memoryDao.deleteForAgent(id, agentId)
        notifyChanged()
    }
    suspend fun deleteByAgent(agentId: String) = lock.withLock {
        memoryDao.deleteByAgent(agentId)
        undoEpoch++
        notifyChanged()
    }
    suspend fun deleteAll() = lock.withLock {
        memoryDao.deleteAll()
        undoEpoch++
        notifyChanged()
    }

    suspend fun listAll(agentId: String = "default"): List<MemoryEntity> = memoryDao.listAll(agentId)
        .filter { it.agentId == agentId }.mapNotNull { codec.decode(it) }

    suspend fun listAllAgents(): List<MemoryEntity> = memoryDao.listAllAgents().mapNotNull { codec.decode(it) }
    suspend fun getById(id: String): MemoryEntity? = memoryDao.getById(id)?.let { codec.decode(it) }
    suspend fun count(): Int = memoryDao.count()
    suspend fun countByAgent(agentId: String): Int = memoryDao.countByAgent(agentId)
    suspend fun getDistinctAgentIds(): List<String> = memoryDao.getDistinctAgentIds()

    fun formatMemoriesForContext(memories: List<MemoryEntity>, maxBytes: Int = MemoryContextFormatter.DEFAULT_MAX_BYTES): String =
        MemoryContextFormatter.format(memories, maxBytes)

    private suspend fun readForWrite(agentId: String): List<MemoryEntity> = memoryDao.listAll(agentId)
        .filter { it.agentId == agentId }.map { checkNotNull(codec.decode(it)) { "Existing memory cannot be read" } }

    private suspend fun store(memory: MemoryEntity) {
        require(listOf(memory.topic, memory.content, memory.keywords).none(MemoryWriteRules::sensitive)) { "Sensitive memory" }
        memoryDao.upsert(codec.encode(memory))
        notifyChanged()
    }

    private fun versionAfter(entry: MemoryEntity?) = maxOf(System.currentTimeMillis(), (entry?.updatedAt ?: 0L) + 1)
}
