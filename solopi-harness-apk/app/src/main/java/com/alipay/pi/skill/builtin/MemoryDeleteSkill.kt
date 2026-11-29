package com.alipay.pi.skill.builtin

import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.memory.MemoryWriteRules
import com.alipay.pi.memory.currentChatMemoryTurn
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonParser

class MemoryDeleteSkill(private val memoryManager: MemoryManager) : Skill {
    override val id = "builtin_memory_delete"
    override val displayName = "记忆删除"
    override val description = "根据用户原话删除一条已保存的长期记忆。"
    override val isDeletable: Boolean get() = false

    override fun getToolDefinitions() = listOf(ToolDefinition(
        name = "memory_delete",
        description = "Forget exactly one memory of the current agent, when the user explicitly asks to forget it. Search for its topic first.",
        parameters = JsonParser.parseString("""
            {"type":"object","properties":{
              "topic":{"type":"string","description":"The existing memory topic"},
              "quote":{"type":"string","description":"The user's exact request identifying which memory to forget"}
            },"required":["topic","quote"]}
        """.trimIndent()).asJsonObject
    ))

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val turn = currentChatMemoryTurn()?.takeIf { it.useMemory && it.conversationId != null }
            ?: return toolCall.memoryError("Memory deletion requires an active chat turn")
        val quote = MemoryWriteRules.providedQuote(turn.userText, toolCall.memoryArg("quote").orEmpty())
            ?.takeIf(MemoryWriteRules::forgets) ?: return toolCall.memoryError("Quote an explicit request to forget one memory")
        if (!MemoryWriteRules.forgets(turn.userText)) return toolCall.memoryError("The current request does not authorize forgetting")
        val topic = toolCall.memoryArg("topic") ?: return toolCall.memoryError("A memory topic is required")
        val match = memoryManager.listAll(turn.agentId)
            .filter { it.topic.equals(topic, ignoreCase = true) && MemoryWriteRules.identifies(it, quote) }
            .singleOrNull() ?: return toolCall.memoryError("The request does not identify a unique memory of the current agent")
        val change = memoryManager.forgetFromChat(match, turn.allowWrites)
            ?: return toolCall.memoryError("Memory changed or deletion is disabled")
        turn.record(change)
        return ToolResult(toolCall.id, "Memory forgotten.")
    }
}
