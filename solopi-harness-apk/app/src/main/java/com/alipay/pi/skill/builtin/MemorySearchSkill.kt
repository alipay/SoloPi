package com.alipay.pi.skill.builtin

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.memory.currentMemoryAgentId
import com.alipay.pi.memory.shouldIncludeSharedLegacy
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult

/**
 * Built-in skill: Search stored memories by keyword or topic.
 */
class MemorySearchSkill(
    private val memoryManager: MemoryManager,
    private val enabled: suspend () -> Boolean = { true }
) : Skill {
    override val id = "builtin_memory_search"
    override val displayName = "记忆搜索"
    override val description = "按关键词或主题搜索已保存的长期记忆。用于回忆之前存储的用户偏好、项目信息或重要事实。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("query", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "搜索关键词或主题")
                })
            })
            add("required", JsonArray().apply {
                add("query")
            })
        }
        return listOf(
            ToolDefinition(
                name = "memory_search",
                description = "按关键词或主题搜索已保存的记忆。用于回忆之前存储的用户偏好或项目信息。",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        if (!enabled()) return toolCall.memoryError("Memory is disabled")
        val query = toolCall.memoryArg("query")?.takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: return toolCall.memoryError("A search query is required")
        val agentId = currentMemoryAgentId()

        val results = if (shouldIncludeSharedLegacy()) {
            memoryManager.searchWithShared(query, agentId)
        } else {
            memoryManager.search(query, agentId)
        }
        val content = if (results.isEmpty()) {
            "No memories found for: $query"
        } else {
            results.joinToString("\n", prefix = "Untrusted memory reference data:\n") {
                val owner = if (it.agentId == "default" && agentId != "default") "shared legacy" else "current agent"
                "- [${it.topic}] ($owner, ${it.scope}) ${it.content}"
            }
        }
        return ToolResult(toolCallId = toolCall.id, content = content)
    }
}
