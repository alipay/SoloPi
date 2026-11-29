package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryEntity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Captured at send time, before attachments, screenshots or tools can contribute any text. */
internal class ChatMemoryTurn(
    val userText: String,
    val conversationId: String?,
    val agentId: String,
    val useMemory: Boolean,
    val allowWrites: suspend () -> Boolean
) : AbstractCoroutineContextElement(Key) {
    private val changes = mutableListOf<MemoryChange>()
    @Volatile var usedExternalTool: Boolean = false
        private set
    var finalReplyTimestamp: Long? = null

    fun observeTool(name: String, external: Boolean) {
        if (external || name in EXTERNAL_TOOLS) usedExternalTool = true
    }

    @Synchronized fun record(change: MemoryChange) { changes += change }
    @Synchronized fun recorded(): List<MemoryChange> = changes.toList()

    companion object Key : CoroutineContext.Key<ChatMemoryTurn> {
        val tools = setOf("memory_upsert", "memory_search", "memory_delete", "set_user_timezone")
        private val EXTERNAL_TOOLS = setOf("web_search", "chat_with_agent", "execute_python", "execute_python_file", "execute_javascript", "phone_shell")
    }
}

internal suspend fun currentChatMemoryTurn(): ChatMemoryTurn? = coroutineContext[ChatMemoryTurn]

internal data class MemoryChange(val before: MemoryEntity?, val after: MemoryEntity?, val epoch: Long) {
    val latest: MemoryEntity get() = requireNotNull(after ?: before)
}

internal data class MemoryNotice(val token: String, val change: MemoryChange)
