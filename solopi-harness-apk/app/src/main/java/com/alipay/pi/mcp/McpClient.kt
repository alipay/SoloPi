package com.alipay.pi.mcp

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * MCP (Model Context Protocol) client for Android.
 * Connects to MCP servers via HTTP/SSE to discover and invoke tools.
 * Mirrors QwenPaw's MCPStatefulClient.
 */
class McpClient(
    private val config: McpServerConfig,
    private val okHttpClient: OkHttpClient,
    private val gson: Gson
) {
    private var cachedTools: List<McpTool>? = null

    /** List tools from MCP server */
    suspend fun listTools(): List<McpTool> = withContext(Dispatchers.IO) {
        cachedTools?.let { return@withContext it }

        val requestBody = gson.toJson(mapOf(
            "jsonrpc" to "2.0",
            "id" to 1,
            "method" to "tools/list",
            "params" to emptyMap<String, Any>()
        ))

        val request = Request.Builder()
            .url(config.url)
            .apply { config.headers.forEach { (k, v) -> addHeader(k, v) } }
            .post(requestBody.toRequestBody("application/json".toMediaType()))
            .build()

        val response = okHttpClient.newCall(request).execute()
        val body = response.body?.string() ?: throw RuntimeException("Empty response")
        val jsonResponse = gson.fromJson(body, JsonObject::class.java)
        val result = jsonResponse.getAsJsonObject("result")
        val toolsResponse = gson.fromJson(result, McpToolsResponse::class.java)

        val tools = toolsResponse.tools.filter { tool ->
            config.toolWhitelist?.contains(tool.name) ?: true
        }
        cachedTools = tools
        tools
    }

    /** Convert MCP tools to ToolDefinitions for function calling */
    suspend fun getToolDefinitions(): List<ToolDefinition> {
        return listTools().map { mcpTool ->
            ToolDefinition(
                name = sanitizeToolName("${config.id}_${mcpTool.name}"),
                description = mcpTool.description ?: mcpTool.name,
                parameters = mcpTool.inputSchema ?: JsonObject()
            )
        }
    }

    /** Call a tool on the MCP server */
    suspend fun callTool(toolName: String, arguments: JsonObject?): String = withContext(Dispatchers.IO) {
        // Strip server prefix to get original tool name
        val originalName = toolName.removePrefix("${config.id}_")

        val requestBody = gson.toJson(mapOf(
            "jsonrpc" to "2.0",
            "id" to 2,
            "method" to "tools/call",
            "params" to mapOf(
                "name" to originalName,
                "arguments" to (arguments ?: JsonObject())
            )
        ))

        val request = Request.Builder()
            .url(config.url)
            .apply { config.headers.forEach { (k, v) -> addHeader(k, v) } }
            .post(requestBody.toRequestBody("application/json".toMediaType()))
            .build()

        val response = okHttpClient.newCall(request).execute()
        val body = response.body?.string() ?: throw RuntimeException("Empty response")
        val jsonResponse = gson.fromJson(body, JsonObject::class.java)

        if (jsonResponse.has("error")) {
            val error = jsonResponse.getAsJsonObject("error")
            throw RuntimeException(error.get("message")?.asString ?: "MCP error")
        }

        val result = jsonResponse.getAsJsonObject("result")
        val content = gson.fromJson(result, McpCallToolResponse::class.java)
        content.content?.joinToString("\n") { it.text ?: "" } ?: ""
    }

    /** Execute as a ToolResult */
    suspend fun execute(toolCall: ToolCall): ToolResult {
        return try {
            val result = callTool(toolCall.name, toolCall.arguments)
            ToolResult(toolCallId = toolCall.id, content = result)
        } catch (e: Exception) {
            ToolResult(toolCallId = toolCall.id, content = "MCP Error: ${e.message}", isError = true)
        }
    }

    fun invalidateCache() { cachedTools = null }

    private fun sanitizeToolName(name: String): String {
        return name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64)
    }
}
