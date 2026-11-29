package com.alipay.pi.skill.builtin

import com.google.gson.JsonObject
import com.alipay.pi.a2a.A2ARegistry
import com.alipay.pi.agent.AgentRegistry
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult

/**
 * Built-in skill: List available agents.
 * Allows the AI to discover what agents are available in the system,
 * including both local personas (AgentRegistry) and A2A specialists/remote agents.
 */
class ListAgentsSkill(
    private val agentRegistry: AgentRegistry,
    private val a2aRegistry: A2ARegistry? = null
) : Skill {
    override val id = "builtin_list_agents"
    override val displayName = "智能体列表"
    override val description = "列出系统中所有可用的 AI 智能体（Agent）及其配置信息，包括本地专家和远程 Agent。用于了解有哪些专业智能体可以协作。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject())
        }

        return listOf(
            ToolDefinition(
                name = "list_agents",
                description = "列出所有可用的 AI 智能体及其描述，包括本地专家 Agent 和远程 Agent（如 CodeFuse）",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return when (toolCall.name) {
            "list_agents" -> listAgents(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
    }

    private fun listAgents(toolCall: ToolCall): ToolResult {
        val agents = agentRegistry.listAgents()
        val currentId = agentRegistry.getCurrentAgentId()

        val result = buildString {
            appendLine("Available Agents (${agents.size}):")
            appendLine("---")
            agents.forEach { agent ->
                val isCurrent = if (agent.id == currentId) " [ACTIVE]" else ""
                appendLine("- ID: ${agent.id}$isCurrent")
                appendLine("  Name: ${agent.name}")
                appendLine("  Model: ${agent.model}")
                if (agent.skills.isNotEmpty()) {
                    appendLine("  Skills: ${agent.skills.joinToString(", ")}")
                }
                appendLine()
            }

            // A2A agents (local specialists + remote)
            val a2aAgents = a2aRegistry?.listAgents() ?: emptyList()
            if (a2aAgents.isNotEmpty()) {
                appendLine("A2A Agents (${a2aAgents.size}):")
                appendLine("---")
                a2aAgents.forEach { card ->
                    val tag = if (card.isLocal) "[本地]" else "[远程]"
                    appendLine("- ID: ${card.id} $tag")
                    appendLine("  Name: ${card.name}")
                    appendLine("  Role: ${card.role}")
                    if (card.capabilities.isNotEmpty()) {
                        appendLine("  Capabilities: ${card.capabilities.joinToString(", ")}")
                    }
                    if (!card.isLocal && card.endpoint != null) {
                        appendLine("  Endpoint: ${card.endpoint}")
                    }
                    appendLine()
                }
            }
        }

        return ToolResult(toolCallId = toolCall.id, content = result)
    }
}
