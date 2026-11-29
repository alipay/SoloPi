package com.alipay.pi.skill.builtin

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Built-in skill: Web search (placeholder for actual search API).
 * Mirrors QwenPaw's web browsing/search capabilities.
 */
class WebSearchSkill(
    private val okHttpClient: OkHttpClient,
    private val gson: Gson
) : Skill {
    override val id = "builtin_web_search"
    override val displayName = "网络搜索"
    override val description = "搜索互联网获取信息。当需要查找实时数据、最新资讯或不确定的事实性信息时使用。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("query", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "搜索关键词")
                })
            })
            add("required", gson.toJsonTree(listOf("query")))
        }
        return listOf(
            ToolDefinition(
                name = "web_search",
                description = "搜索互联网信息，返回搜索结果",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult = withContext(Dispatchers.IO) {
        val query = toolCall.arguments.get("query")?.asString
            ?: return@withContext ToolResult(toolCall.id, "Missing 'query' parameter", isError = true)

        // Placeholder: In production, integrate with a real search API
        // For now, return a message indicating the search was requested
        ToolResult(
            toolCallId = toolCall.id,
            content = "Search results for: \"$query\"\n[Note: Connect a search API (e.g. SerpAPI, Bing) for real results]"
        )
    }
}
