package com.alipay.pi.skill.builtin

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.a2a.A2ARegistry
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult

/**
 * Built-in skill: send a message/task to another agent and get its real response.
 *
 * M9 wiring: targets the A2A specialist topology. `to_agent_id` resolves to a registered local
 * specialist (dispatcher / executor / performance / assertor / corrector) via [A2ARegistry];
 * `message` becomes the task intent/payload. This replaces the former placeholder that only
 * echoed the request.
 *
 * The `dispatcher` specialist is the general-purpose entry: a plain natural-language message to
 * it runs the full orchestrate flow (plan → execute → perf → assert → correct → summary). The
 * other specialists accept targeted intents (e.g. assertor + an expectation).
 */
class ChatWithAgentSkill(
    private val registry: A2ARegistry
) : Skill {
    override val id = "builtin_chat_with_agent"
    override val displayName = "智能体协作"
    override val description = "向另一个专业智能体发送任务并获取真实回复。用于多智能体协作，将任务委派给具有不同专长的智能体处理。支持自然语义直接生成用例(orchestrate_with_save)和临时执行(orchestrate_ephemeral)。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("to_agent_id", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "目标智能体角色：'dispatcher'(任务分发+编排)、'executor'(执行用例)、'performance'(采集性能)、'assertor'(断言)、'corrector'(用例修正)、'logcat_analyzer'(日志分析)、'orchestrate'/'codefuse'/'电脑'/'远程'(远程CodeFuse Agent)")
                })
                add("message", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "发送给目标智能体的任务描述/自然语言目标")
                })
                add("intent", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "可选调度意图：'orchestrate_ephemeral'(临时执行不保存)、'orchestrate_with_save'(自动生成用例并保存后执行)。默认根据场景自动选择。")
                })
            })
            add("required", JsonArray().apply {
                add("to_agent_id")
                add("message")
            })
        }
        return listOf(
            ToolDefinition(
                name = "chat_with_agent",
                description = "向另一个智能体发送任务并获取回复（已落地 A2A 多智能体协作，非占位）。dispatcher 可直接接收自然语言测试目标并编排其余各 Agent。支持 orchestrate_with_save 自动生成并保存用例。",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val toAgentId = toolCall.arguments.get("to_agent_id")?.asString
            ?: return ToolResult(toolCall.id, err("to_agent_id is required"))
        val message = toolCall.arguments.get("message")?.asString
            ?: return ToolResult(toolCall.id, err("message is required"))
        val explicitIntent = toolCall.arguments.get("intent")?.asString?.trim()

        // Normalize the receiver id to a known A2A role.
        val role = resolveRole(toAgentId)
            ?: return ToolResult(toolCall.id, err("unknown agent '$toAgentId'. Valid: ${A2ARole.LOCAL_ROLES.joinToString()}"))

        // Build the task. For the dispatcher, treat the message as a natural-language goal and
        // ask it to orchestrate. For remote agents, pass through as natural-language chat.
        // For other local specialists, run a capability-appropriate default intent.
        val intent: String
        val payload = JsonObject()

        // Check if the resolved role points to a remote agent
        val targetCard = registry.getCard(role)
        val isRemote = targetCard != null && !targetCard.isLocal

        // If the role looks like a remote/orchestrator alias but no remote agent is configured,
        // give a clear user-facing error instead of silently routing to wrong local handler
        if (!isRemote && role == A2ARole.ORCHESTRATOR) {
            return ToolResult(toolCall.id, err(
                "未找到远程 Agent「$toAgentId」。请在「设置 → 远程 Agent 管理」中添加 CodeFuse 桌面端点。" +
                "启动桌面 A2A Server: python3 desktop/a2a_server.py --port 8765 --token <your-token>"
            ))
        }

        if (isRemote) {
            // Remote agent: natural-language pass-through
            intent = explicitIntent?.ifBlank { null } ?: "chat"
            payload.addProperty("goal", message)
            payload.addProperty("message", message)
        } else when (role) {
            A2ARole.DISPATCHER -> {
                // Support explicit intent selection:
                // - "orchestrate_with_save" → auto-generate + save case + execute (自然语义生成用例)
                // - "orchestrate_ephemeral" → temp execution without saving (临时执行)
                // - default: auto-select based on message content
                intent = when {
                    explicitIntent == "orchestrate_with_save" -> "orchestrate_with_save"
                    explicitIntent == "orchestrate_ephemeral" -> "orchestrate_ephemeral"
                    explicitIntent == "orchestrate" -> "orchestrate"
                    else -> {
                        // Auto-select: if the message looks like it wants to create/save a test case
                        // (e.g. "生成用例", "创建测试", "保存用例"), use with_save; otherwise ephemeral
                        if (message.contains("生成用例") || message.contains("创建测试") ||
                            message.contains("保存用例") || message.contains("新建用例") ||
                            message.contains("写出用例") || message.contains("生成测试")) {
                            "orchestrate_with_save"
                        } else {
                            "orchestrate_ephemeral"
                        }
                    }
                }
                payload.addProperty("goal", message)
            }
            A2ARole.ASSERTOR -> {
                intent = "judge_screenshot"
                payload.addProperty("expectation", message)
            }
            A2ARole.PERFORMANCE -> intent = "sample"
            A2ARole.EXECUTOR -> {
                intent = "run_cases"
                payload.addProperty("note", "executor 需要 caseIds，请改用 dispatcher 编排")
            }
            A2ARole.CORRECTOR -> {
                intent = "suggest_fix"
                payload.addProperty("error", message)
                payload.addProperty("caseId", toolCall.arguments.get("caseId")?.asString ?: "")
            }
            A2ARole.LOGCAT_ANALYZER -> {
                val reportId = toolCall.arguments.get("reportId")?.asString
                val runId = toolCall.arguments.get("runId")?.asString
                intent = if (runId != null) "analyze_logcat_run" else "analyze_logcat"
                if (runId != null) {
                    payload.addProperty("runId", runId)
                } else if (reportId != null) {
                    payload.addProperty("reportId", reportId)
                } else {
                    payload.addProperty("note", message)
                }
            }
            else -> intent = "orchestrate"
        }

        val result = registry.sendTask(role, senderId = "chat", intent = intent, payload = payload)

        val resp = JsonObject().apply {
            addProperty("to_agent", role)
            addProperty("success", result.success)
            addProperty("intent", intent)
            addProperty("content", result.content)
            result.error?.let { addProperty("error", it) }
            if (result.data.size() > 0) add("data", result.data)
        }
        return ToolResult(toolCall.id, resp.toString())
    }

    /** Map free-form ids / names to canonical A2A role ids or remote agent ids. */
    private fun resolveRole(input: String): String? {
        val role = when (input.lowercase().trim()) {
            A2ARole.DISPATCHER, "dispatch", "分发", "编排" -> A2ARole.DISPATCHER
            "orchestrate" -> A2ARole.DISPATCHER  // explicit: use persisted-case orchestration
            A2ARole.EXECUTOR, "execute", "执行" -> A2ARole.EXECUTOR
            A2ARole.PERFORMANCE, "perf", "性能" -> A2ARole.PERFORMANCE
            A2ARole.ASSERTOR, "assert", "断言" -> A2ARole.ASSERTOR
            A2ARole.CORRECTOR, "correct", "修正" -> A2ARole.CORRECTOR
            A2ARole.LOGCAT_ANALYZER, "logcat", "日志", "日志分析", "log" -> A2ARole.LOGCAT_ANALYZER
            // Remote/CodeFuse aliases
            A2ARole.ORCHESTRATOR, "codefuse", "电脑", "远程", "remote", "desktop", "桌面" -> resolveRemoteAgent(input)
            else -> input.takeIf { registry.isLocal(it) || registry.getCard(it) != null }
        }
        return role
    }

    /**
     * Resolve a remote agent from aliases. If the input matches a registered remote card's id
     * or name, return that id. If there's exactly one remote agent, return it as default for
     * all orchestrator aliases. Otherwise return the ORCHESTRATOR constant (will fail with
     * "unknown agent" if no remote is registered).
     */
    private fun resolveRemoteAgent(input: String): String {
        val remoteCards = registry.listAgents().filter { !it.isLocal }
        // Exact id match
        remoteCards.firstOrNull { it.id == input }?.let { return it.id }
        // Name match (case-insensitive)
        val lc = input.lowercase()
        remoteCards.firstOrNull { it.name.lowercase() == lc }?.let { return it.id }
        // If exactly one remote agent, use it as the default
        if (remoteCards.size == 1) return remoteCards.first().id
        // If multiple, prefer orchestrator role
        remoteCards.firstOrNull { it.role == A2ARole.ORCHESTRATOR }?.let { return it.id }
        // Fallback: return the literal "orchestrator" — will fail gracefully in sendTask
        return A2ARole.ORCHESTRATOR
    }

    private fun err(msg: String): String =
        JsonObject().apply { addProperty("success", false); addProperty("message", msg) }.toString()
}
