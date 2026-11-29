package com.alipay.pi.agent

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.memory.MemoryManager

class AgentRuntime(
    val config: AgentConfig,
    val memoryManager: MemoryManager
) {
    val messageHistory: MutableList<ChatMessage> = mutableListOf()

    suspend fun buildSystemPrompt(): String {
        val memories = memoryManager.search("", config.id, maxResults = 10)
        val memoryContext = memoryManager.formatMemoriesForContext(memories)
        return config.systemPrompt + memoryContext
    }

    fun clearHistory() {
        messageHistory.clear()
    }
}
