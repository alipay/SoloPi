package com.alipay.pi.skill.builtin

import com.alipay.pi.data.model.AgentConfig
import com.alipay.pi.data.repository.AgentConfigRepository
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** Local configuration only; creating an agent does not activate it or enable replies. */
class AgentConfigSkill internal constructor(
    private val list: suspend () -> List<AgentConfig>,
    private val create: suspend (String, String) -> AgentConfig,
) : Skill {
    constructor(repository: AgentConfigRepository) : this(
        { repository.agentsFlow.first() }, { name, instructions -> repository.createReplyAgent(name, instructions) }
    )

    override val id = "builtin_agent_config"
    override val displayName = "Agent 配置"
    override val description = "查询本地 Agent 或创建专用于文本回复的 Agent。"

    override fun getToolDefinitions(): List<ToolDefinition> = listOf(
        ToolDefinition("list_configured_agents", "列出本地已配置的 Agent ID、名称和描述；不返回提示词或记忆。", schema()),
        ToolDefinition("create_reply_agent", "按用户明确要求创建文本回复 Agent；同名不同内容会拒绝。不会启用规则或发送消息。", schema(
            "name" to "Agent 名称，最多 80 字符", "instructions" to "用户明确提供的回复行为要求，最多 4000 字符"
        ))
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return try {
            val response = when (toolCall.name) {
                "list_configured_agents" -> JsonObject().apply {
                    addProperty("success", true)
                    add("agents", JsonArray().apply { list().forEach { add(it.publicJson()) } })
                }
                "create_reply_agent" -> {
                    val name = toolCall.arguments.validString("name", 80)
                    val instructions = toolCall.arguments.validString("instructions", 4_000)
                    val agent = create(name, instructions)
                    JsonObject().apply { addProperty("success", true); add("agent", agent.publicJson()) }
                }
                else -> return ToolResult(toolCall.id, "Unknown tool", isError = true)
            }
            ToolResult(toolCall.id, response.toString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult(toolCall.id, "Invalid agent parameters", isError = true)
        } catch (e: IllegalStateException) {
            ToolResult(toolCall.id, e.message ?: "Agent configuration failed", isError = true)
        }
    }
}

private fun AgentConfig.publicJson() = JsonObject().apply {
    addProperty("id", id)
    addProperty("name", name)
    addProperty("description", description)
}

private fun JsonObject.validString(key: String, max: Int): String {
    val value = get(key)
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString)
    return value.asString.trim().also { require(it.isNotEmpty() && it.length <= max) }
}

private fun schema(vararg fields: Pair<String, String>) = JsonObject().apply {
    addProperty("type", "object")
    addProperty("additionalProperties", false)
    add("properties", JsonObject().apply {
        fields.forEach { (key, description) -> add(key, JsonObject().apply {
            addProperty("type", "string"); addProperty("description", description)
        }) }
    })
    if (fields.isNotEmpty()) add("required", JsonArray().apply { fields.forEach { add(it.first) } })
}
