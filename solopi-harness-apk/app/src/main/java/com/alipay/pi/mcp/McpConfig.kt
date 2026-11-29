package com.alipay.pi.mcp

/**
 * MCP server configuration.
 * Supports streamable_http and sse transports (stdio not applicable on Android).
 */
data class McpServerConfig(
    val id: String,
    val name: String,
    val url: String, // HTTP/SSE endpoint
    val transport: McpTransport = McpTransport.STREAMABLE_HTTP,
    val headers: Map<String, String> = emptyMap(),
    val toolWhitelist: Set<String>? = null // null = all tools enabled
)

enum class McpTransport {
    STREAMABLE_HTTP,
    SSE
}
