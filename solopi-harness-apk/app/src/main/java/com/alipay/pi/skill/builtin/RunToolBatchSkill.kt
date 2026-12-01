package com.alipay.pi.skill.builtin

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.requiring
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Built-in skill: Batch tool execution.
 * Allows running multiple tool calls in parallel for efficiency.
 */
class RunToolBatchSkill(private val skillRegistry: SkillRegistry) : Skill {
    override val id = "builtin_run_tool_batch"
    override val displayName = "批量工具调用"
    override val description = "并行执行多个互不依赖的工具调用并返回所有结果。适用于需要同时进行多项独立操作以提升效率的场景。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("tool_calls", JsonObject().apply {
                    addProperty("type", "array")
                    addProperty("description", "要并行执行的工具调用列表，每项包含 'name'（工具名）和 'arguments'（工具参数对象）")
                    add("items", JsonObject().apply {
                        addProperty("type", "object")
                        add("properties", JsonObject().apply {
                            add("name", JsonObject().apply {
                                addProperty("type", "string")
                                addProperty("description", "要调用的工具名称")
                            })
                            add("arguments", JsonObject().apply {
                                addProperty("type", "object")
                                addProperty("description", "传递给工具的参数")
                            })
                        })
                    })
                })
            })
            add("required", JsonArray().apply { add("tool_calls") })
        }

        return listOf(
            ToolDefinition(
                name = "run_tool_batch",
                description = "并行执行多个工具调用并返回所有结果。适用于同时运行互不依赖的操作。",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return when (toolCall.name) {
            "run_tool_batch" -> runBatch(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
    }

    private suspend fun runBatch(toolCall: ToolCall): ToolResult {
        val toolCallsArray = toolCall.arguments.getAsJsonArray("tool_calls")
            ?: return ToolResult(toolCall.id, "Missing required parameter: tool_calls", isError = true)

        if (toolCallsArray.size() == 0) {
            return ToolResult(toolCall.id, "tool_calls array is empty", isError = true)
        }

        return try {
            val results = coroutineScope {
                toolCallsArray.mapIndexed { index, element ->
                    async {
                        val obj = element.asJsonObject
                        val name = obj.get("name")?.asString ?: "unknown"
                        val arguments = obj.getAsJsonObject("arguments") ?: JsonObject()
                        val subCall = ToolCall(
                            id = "${toolCall.id}_batch_$index",
                            name = name,
                            arguments = arguments
                        )
                        name to skillRegistry.executeTool(subCall)
                    }
                }.awaitAll()
            }

            val output = buildString {
                appendLine("Batch execution completed (${results.size} tools):")
                appendLine("---")
                results.forEachIndexed { index, (name, result) ->
                    appendLine("${index + 1}. [$name] ${if (result.isError) "ERROR: " else ""}${result.content}")
                }
            }

            val result = ToolResult(toolCallId = toolCall.id, content = output)
            val permission = results.firstNotNullOfOrNull { it.second.requiredPermission }
            if (permission == null) result else result.requiring(permission)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            ToolResult(toolCallId = toolCall.id, content = "Batch execution failed: ${e.message}", isError = true)
        }
    }
}
