package com.alipay.pi.skill.builtin

import com.alipay.pi.data.db.MemorySource
import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.memory.MemoryWriteRules
import com.alipay.pi.memory.currentChatMemoryTurn
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonParser

class MemoryUpsertSkill(private val memoryManager: MemoryManager) : Skill {
    override val id = "builtin_memory_upsert"
    override val displayName = "记忆存储"
    override val description = "根据用户本轮明确请求，保存或更新长期事实、偏好或做法。做法需要确认。"

    override fun getToolDefinitions() = listOf(ToolDefinition(
        name = "memory_upsert",
        description = "Save or update a lasting memory the user asked to remember. Quote their exact words including the request or durable instruction. Procedures require confirmation.",
        parameters = JsonParser.parseString("""
            {"type":"object","properties":{
              "topic":{"type":"string","description":"Short stable key identifying this memory"},
              "content":{"type":"string","description":"One lasting fact, preference or procedure in the user's language, max 200 characters"},
              "quote":{"type":"string","description":"Exact words from the current user message"},
              "keywords":{"type":"string","description":"Optional comma-separated search terms"},
              "scope":{"type":"string","enum":["user","project"]},
              "kind":{"type":"string","enum":["fact","preference","procedure"]}
            },"required":["topic","content","quote","kind"]}
        """.trimIndent()).asJsonObject
    ))

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val turn = currentChatMemoryTurn()?.takeIf { it.useMemory && it.conversationId != null }
            ?: return toolCall.memoryError("Memory writing requires an active chat turn")
        val quote = MemoryWriteRules.providedQuote(turn.userText, toolCall.memoryArg("quote").orEmpty())
            ?.takeIf(MemoryWriteRules::allowsExplicitSave) ?: return toolCall.memoryError("Quote the user's exact request to remember")
        val topic = toolCall.memoryArg("topic").orEmpty()
        val content = toolCall.memoryArg("content").orEmpty()
        val keywords = toolCall.memoryArg("keywords").orEmpty()
        val kind = toolCall.memoryArg("kind")?.takeIf { it in MemoryWriteRules.kinds }
            ?: return toolCall.memoryError("A valid memory kind is required")
        val scope = toolCall.memoryArg("scope").takeIf { it == "project" } ?: "user"
        if (MemoryWriteRules.blocksSave(turn.userText) || MemoryWriteRules.sensitive(turn.userText) ||
            !MemoryWriteRules.permitsWrite(topic, content, keywords, quote)) {
            return toolCall.memoryError("Memory is temporary, sensitive, or unsupported by the user's words")
        }
        if (!turn.allowWrites()) return toolCall.memoryError("Memory writing is disabled")
        val change = memoryManager.saveFromChat(turn.agentId, topic, content, keywords, MemoryWriteRules.kind(kind, quote, content), scope,
            MemorySource(quote, requireNotNull(turn.conversationId)), replaceTopic = true, allowed = turn.allowWrites)
        change?.let(turn::record)
        val status = when {
            change == null -> "No memory was changed. It may already exist, be pending, or be unavailable."
            change.after?.pending == true -> "Procedure saved as pending user confirmation. It does not take effect yet."
            else -> "Memory saved."
        }
        return ToolResult(toolCall.id, status)
    }
}

internal fun ToolCall.memoryArg(name: String): String? = arguments.get(name)
    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()

internal fun ToolCall.memoryError(message: String) = ToolResult(id, message, isError = true)
