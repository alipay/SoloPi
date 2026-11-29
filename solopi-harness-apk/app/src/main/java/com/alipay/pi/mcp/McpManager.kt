package com.alipay.pi.mcp

import com.google.gson.Gson
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages MCP server connections and exposes their tools as Skills.
 * Mirrors QwenPaw's MCPClientManager with hot-reload support.
 */
@Singleton
class McpManager @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val gson: Gson,
    private val skillRegistry: SkillRegistry
) {
    private val clients = mutableMapOf<String, McpClient>()
    private val mcpSkills = mutableMapOf<String, McpSkillAdapter>()

    /** Add/update an MCP server connection */
    suspend fun addServer(config: McpServerConfig) {
        // Remove old if exists
        removeServer(config.id)

        val client = McpClient(config, okHttpClient, gson)
        clients[config.id] = client

        // Create skill adapter and register
        val skill = McpSkillAdapter(config.id, client)
        mcpSkills[config.id] = skill
        skillRegistry.register(skill)
    }

    /** Remove an MCP server */
    fun removeServer(serverId: String) {
        mcpSkills.remove(serverId)?.let { skillRegistry.unregister(it.id) }
        clients.remove(serverId)
    }

    /** Refresh tools from all connected servers */
    suspend fun refreshAll() {
        clients.values.forEach { it.invalidateCache() }
        mcpSkills.forEach { (id, skill) ->
            skillRegistry.unregister(id)
            skillRegistry.register(skill)
        }
    }

    fun getConnectedServers(): List<String> = clients.keys.toList()
}

/**
 * Adapts an MCP client to the Skill interface.
 */
class McpSkillAdapter(
    override val id: String,
    private val client: McpClient
) : Skill {

    override val displayName: String get() = "MCP: $id"
    override val description: String get() = "MCP Server: $id"
    override val category: String = "mcp"

    private var toolDefs: List<ToolDefinition>? = null

    override fun getToolDefinitions(): List<ToolDefinition> {
        return toolDefs ?: emptyList()
    }

    suspend fun refreshTools() {
        toolDefs = client.getToolDefinitions()
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return client.execute(toolCall)
    }
}
