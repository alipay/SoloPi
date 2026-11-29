package com.alipay.pi.mcp

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

/** MCP tool listing response */
data class McpToolsResponse(
    val tools: List<McpTool>
)

data class McpTool(
    val name: String,
    val description: String?,
    @SerializedName("inputSchema") val inputSchema: JsonObject?
)

/** MCP tool call request */
data class McpCallToolRequest(
    val method: String = "tools/call",
    val params: McpCallToolParams
)

data class McpCallToolParams(
    val name: String,
    val arguments: JsonObject?
)

/** MCP tool call response */
data class McpCallToolResponse(
    val content: List<McpContent>?
)

data class McpContent(
    val type: String, // "text", "image", etc.
    val text: String?
)
