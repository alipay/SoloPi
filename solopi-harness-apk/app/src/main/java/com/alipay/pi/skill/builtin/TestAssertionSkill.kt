package com.alipay.pi.skill.builtin

import com.alipay.pi.data.model.TestAssertion
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.requiring
import com.alipay.pi.testing.ScreenshotJudge
import com.alipay.pi.testing.TestAssertionEvaluator
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

/**
 * Built-in skill exposing test assertions to the Agent Loop. Lets the LLM drive explicit
 * pass/fail checks during a one-shot natural-language test, independent of the replay engine.
 *
 * Tools:
 *  - assert_element   : check an element is present / absent (text/resourceId/contentDescription)
 *  - assert_text      : screen text contains / regex-matches
 *  - assert_screenshot: capture a screenshot and (eventually) ask the LLM to judge it.
 *    The local implementation captures + records but defers the visual verdict to a later
 *    wiring step; it returns passed=true with an observation so runs are not falsely failed.
 *
 * UI tree and screenshots are obtained by invoking `phone_get_ui_tree` / `phone_screenshot`
 * through the shared [SkillRegistry] — the same execution path the Agent Loop and the
 * [com.alipay.pi.testing.TestExecutionEngine] use. Element/text verdicts reuse
 * [TestAssertionEvaluator] so live assertions and replayed assertions never disagree.
 *
 * Mirrors [RunToolBatchSkill]: takes the registry by constructor because it must be
 * registered after the registry itself exists.
 */
class TestAssertionSkill(
    private val skillRegistry: SkillRegistry,
    private val screenshotJudge: ScreenshotJudge
) : Skill {
    override val id = "builtin_test_assertion"
    override val displayName = "测试断言"
    override val description = "提供 UI 测试断言：验证元素存在性、屏幕文本、截图视觉判定。Agent 自然语言测试时可用这些工具做 pass/fail 判定。"
    override val isEditable = false
    override val isDeletable = false

    override fun getToolDefinitions() = listOf(
        ToolDefinition(
            name = "assert_element",
            description = "断言某个 UI 元素是否存在。参数：text/resourceId/contentDescription（至少一个定位条件），should_exist（bool，默认 true）。返回 {passed, reason}。",
            parameters = obj {
                addProperty("type", "object")
                add("properties", obj {
                    add("text", obj { addProperty("type", "string"); addProperty("description", "元素文本") })
                    add("resourceId", obj { addProperty("type", "string"); addProperty("description", "元素资源 ID") })
                    add("contentDescription", obj { addProperty("type", "string"); addProperty("description", "元素内容描述") })
                    add("should_exist", obj { addProperty("type", "boolean"); addProperty("description", "true=应存在，false=应不存在，默认 true") })
                })
            }
        ),
        ToolDefinition(
            name = "assert_text",
            description = "断言当前屏幕文本是否满足条件。参数：text（要检查的文本或正则），mode（contains|matches，默认 contains）。返回 {passed, reason}。",
            parameters = obj {
                addProperty("type", "object")
                add("properties", obj {
                    add("text", obj { addProperty("type", "string"); addProperty("description", "要检查的文本或正则表达式") })
                    add("mode", obj {
                        addProperty("type", "string")
                        add("enum", com.google.gson.JsonArray().apply { add("contains"); add("matches") })
                        addProperty("description", "contains=包含文本，matches=正则匹配，默认 contains")
                    })
                })
                add("required", com.google.gson.JsonArray().apply { add("text") })
            }
        ),
        ToolDefinition(
            name = "assert_screenshot",
            description = "截图并由 LLM 视觉判定是否符合预期。参数：expectation（期望的视觉结果描述）。返回 {passed, reason, observed}。",
            parameters = obj {
                addProperty("type", "object")
                add("properties", obj {
                    add("expectation", obj { addProperty("type", "string"); addProperty("description", "期望在截图中看到的内容") })
                })
                add("required", com.google.gson.JsonArray().apply { add("expectation") })
            }
        )
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult = when (toolCall.name) {
        "assert_element" -> assertElement(toolCall)
        "assert_text" -> assertText(toolCall)
        "assert_screenshot" -> assertScreenshot(toolCall)
        else -> ToolResult(toolCall.id, "Unknown assertion tool: ${toolCall.name}", isError = true)
    }

    private suspend fun assertElement(toolCall: ToolCall): ToolResult {
        val shouldExist = toolCall.arguments.get("should_exist")?.asBoolean ?: true
        val params = mutableMapOf<String, Any?>()
        listOf("text", "resourceId", "contentDescription").forEach {
            toolCall.arguments.get(it)?.asString?.let { v -> params[it] = v }
        }
        if (params.isEmpty()) {
            return ToolResult(toolCall.id, json(false, "assert_element requires at least one of text/resourceId/contentDescription"))
        }
        val tree = invoke("phone_get_ui_tree")
        tree?.requiredPermission?.let { return ToolResult(toolCall.id, json(false, "UI tree unavailable")).requiring(it) }
        val ui = tree?.takeUnless { it.isError }?.content
        val assertion = TestAssertion(
            type = if (shouldExist) "element_exists" else "element_gone",
            params = params
        )
        val v = TestAssertionEvaluator.evaluate(assertion, ui, priorToolErrored = false, priorToolContent = "")
        return ToolResult(toolCall.id, json(v.passed, v.reason, v.observed))
    }

    private suspend fun assertText(toolCall: ToolCall): ToolResult {
        val text = toolCall.arguments.get("text")?.asString
            ?: return ToolResult(toolCall.id, json(false, "text is required"))
        val mode = toolCall.arguments.get("mode")?.asString ?: "contains"
        val type = if (mode == "matches") "text_matches" else "text_contains"
        val tree = invoke("phone_get_ui_tree")
        tree?.requiredPermission?.let { return ToolResult(toolCall.id, json(false, "UI tree unavailable")).requiring(it) }
        val ui = tree?.takeUnless { it.isError }?.content
        val assertion = TestAssertion(type, mapOf("text" to text))
        val v = TestAssertionEvaluator.evaluate(assertion, ui, priorToolErrored = false, priorToolContent = "")
        return ToolResult(toolCall.id, json(v.passed, v.reason, v.observed))
    }

    private suspend fun assertScreenshot(toolCall: ToolCall): ToolResult {
        val expectation = toolCall.arguments.get("expectation")?.asString ?: ""
        val capture = invoke("phone_screenshot")
        capture?.requiredPermission?.let { return ToolResult(toolCall.id, json(false, "screenshot capture failed")).requiring(it) }
        val shot = captureScreenshot(capture?.takeUnless { it.isError }?.content)
            ?: return ToolResult(toolCall.id, json(false, "screenshot capture failed"))
        val verdict = screenshotJudge.judge(shot, expectation)
        return ToolResult(
            toolCall.id,
            json(verdict.passed, verdict.reason, observed = verdict.raw, status = verdict.status.name),
            isError = !verdict.conclusive
        )
    }

    private fun captureScreenshot(content: String?): String? {
        return try {
            JsonParser.parseString(content).asJsonObject.get("message")?.asString
        } catch (e: Exception) { null }
    }

    private suspend fun invoke(name: String): ToolResult? {
        val call = ToolCall(id = UUID.randomUUID().toString(), name = name, arguments = JsonObject())
        return try {
            skillRegistry.executeTool(call)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    private fun json(passed: Boolean, reason: String?, observed: String? = null, status: String? = null): String {
        val o = JsonObject()
        o.addProperty("passed", passed)
        status?.let { o.addProperty("status", it) }
        reason?.let { o.addProperty("reason", it) }
        observed?.let { o.addProperty("observed", it) }
        return o.toString()
    }

    private inline fun obj(build: JsonObject.() -> Unit): JsonObject = JsonObject().apply(build)
}
