package com.alipay.pi.testing

import android.util.Log
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.TestCaseSource
import com.alipay.pi.data.model.TestAssertion
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.repository.ConfigRepository
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.skill.SkillRegistry
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Generates a structured test case (with assertions) from a conversation's message history
 * by asking the LLM to analyze the dialog and produce [TestStep]s.
 *
 * Unlike [TestExecutionEngine.recordFromConversation] which simply extracts tool_calls from
 * the conversation, this class uses the LLM to:
 * 1. Understand the user's testing intent from the natural-language conversation.
 * 2. Map conversational instructions to concrete phone automation tool calls.
 * 3. Infer appropriate assertions for each step based on what the user expected to see.
 *
 * The LLM is prompted to return a JSON array of steps following the [TestStep] schema,
 * including optional [TestAssertion] fields. Low temperature and a strict system prompt
 * minimize hallucination; parsing is defensive (falls back to empty steps on failure).
 */
@Singleton
class TestCaseGenerator @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val configRepository: ConfigRepository,
    private val skillRegistry: SkillRegistry,
    private val testRepository: TestRepository,
    private val gson: Gson
) {
    companion object {
        private const val TAG = "TestCaseGenerator"

        private const val SYSTEM_PROMPT = """你是一个 Android UI 测试用例生成器。我会给你一段用户与 AI 助手的对话记录，以及一段测试意图描述。

你的任务是根据对话内容，生成可回放的自动化测试步骤列表。

## 可用工具

以下是可用的手机操作工具（toolName）及其参数：

- phone_click: 点击屏幕坐标。参数: x(Int), y(Int)
- phone_long_click: 长按屏幕坐标。参数: x(Int), y(Int)
- phone_click_element: 通过元素特征点击。参数: text(String?), resourceId(String?), contentDescription(String?)
- phone_input_text: 输入文本。参数: text(String), clearFirst(Boolean, 默认true)
- phone_swipe: 滑动。参数: direction(String: up/down/left/right), distance(Int, 像素)
- phone_scroll: 滚动。参数: direction(String: up/down), distance(Int, 像素)
- phone_press_back: 按返回键。参数: 无
- phone_press_home: 按 Home 键。参数: 无
- phone_press_recents: 按最近任务键。参数: 无
- phone_open_app: 打开应用。参数: packageName(String)
- phone_open_scheme: 通过 scheme 打开页面。参数: scheme(String)
- phone_wait: 等待。参数: durationMs(Long, 毫秒)

## 断言类型

每个步骤可以带一个可选的 assertion，用于验证操作后的界面状态：

- element_exists: 验证元素存在。参数: text(String?), resourceId(String?), contentDescription(String?)
- element_gone: 验证元素不存在。参数: text(String?), resourceId(String?), contentDescription(String?)
- text_contains: 验证屏幕包含指定文本。参数: text(String)
- text_matches: 验证屏幕文本匹配正则。参数: pattern(String)
- screenshot_judge: 截图由 LLM 视觉判定。参数: expectation(String, 期望看到的视觉描述)

## 输出格式

只输出一个 JSON 对象，不要有任何额外文字或 markdown 代码块：
{
  "name": "用例名称",
  "steps": [
    {
      "toolName": "phone_open_app",
      "arguments": {"packageName": "com.example.app"},
      "assertion": {
        "type": "text_contains",
        "params": {"text": "首页"}
      },
      "expected": "应用首页正常显示"
    },
    {
      "toolName": "phone_click_element",
      "arguments": {"text": "登录"},
      "assertion": {
        "type": "element_exists",
        "params": {"text": "欢迎"}
      },
      "expected": "点击登录后显示欢迎页面"
    }
  ]
}

## 关键规则

1. 只使用上面列出的工具名和断言类型，不要编造不存在的工具。
2. 根据对话中的实际操作和结果推断步骤，不要臆造对话中未提及的操作。
3. 为关键步骤添加断言，特别是：页面跳转验证、输入结果确认、关键元素检查。
4. 如果对话中包含用户对结果的确认或反馈（如"看到XX页面了"），应将其转化为对应断言。
5. arguments 中的参数类型必须正确：Int 用数字，String 用字符串，Boolean 用布尔值。
6. 每个步骤的 expected 字段用简短中文描述期望结果。"""
    }

    data class GenerateResult(
        val caseId: String,
        val name: String,
        val stepCount: Int
    )

    /** Result of ephemeral generation (no persistence). */
    data class EphemeralGenerateResult(
        val name: String,
        val steps: List<TestStep>
    )

    /**
     * Generate a test case from the conversation's messages.
     *
     * @param messages The conversation history (user messages, assistant responses, tool calls/results).
     * @param intent Human-readable test intent (e.g. the first user message).
     * @param name Suggested case name; the LLM may refine it.
     * @return The generated case ID and metadata, or null on failure.
     */
    suspend fun generate(
        messages: List<ChatMessage>,
        intent: String,
        name: String
    ): GenerateResult? = withContext(Dispatchers.IO) {
        val ephemeral = generateFromConversation(messages, intent, name) ?: return@withContext null
        val caseId = testRepository.saveCase(
            name = ephemeral.name,
            intent = intent,
            steps = ephemeral.steps,
            source = TestCaseSource.GENERATED
        )
        Log.i(TAG, "Generated test case: id=$caseId, name=${ephemeral.name}, steps=${ephemeral.steps.size}")
        GenerateResult(caseId = caseId, name = ephemeral.name, stepCount = ephemeral.steps.size)
    }

    /**
     * Generate test steps from a natural-language goal **and automatically persist** the case.
     * Used by the "自然语义直接生成用例" flow: user provides a natural-language goal →
     * LLM generates structured steps → case is saved automatically without requiring a
     * manual "save" click.
     *
     * @param goal Natural-language test goal (e.g. "打开支付宝搜索转账").
     * @param name Suggested case name; the LLM may refine it.
     * @return The generated case ID and metadata, or null on failure.
     */
    suspend fun generateAndSave(
        goal: String,
        name: String = goal.take(50),
        targetPackage: String? = null
    ): GenerateResult? {
        val ephemeral = generateEphemeral(goal, name) ?: return null
        val caseId = testRepository.saveCase(
            name = ephemeral.name,
            intent = goal,
            steps = ephemeral.steps,
            targetPackage = targetPackage,
            source = TestCaseSource.GENERATED
        )
        Log.i(TAG, "generateAndSave: case saved automatically, id=$caseId, name=${ephemeral.name}, steps=${ephemeral.steps.size}")
        return GenerateResult(caseId = caseId, name = ephemeral.name, stepCount = ephemeral.steps.size)
    }

    /**
     * Generate test steps from a natural-language goal **without persisting** the case.
     * Used by [com.alipay.pi.testing.EphemeralTestEngine] for on-the-fly execution.
     *
     * @param goal Natural-language test goal (e.g. "打开支付宝搜索转账").
     * @param name Suggested case name; the LLM may refine it.
     * @return Parsed steps or null on failure.
     */
    suspend fun generateEphemeral(
        goal: String,
        name: String = goal.take(50)
    ): EphemeralGenerateResult? = withContext(Dispatchers.IO) {
        val config = try {
            configRepository.configFlow.first()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load model config for ephemeral generation", e)
            return@withContext null
        }

        val userContent = """用户测试目标：$goal

请根据以上测试目标，生成一个完整的自动化测试步骤列表。
- 直接从目标推断操作步骤（无需对话历史）
- 为关键操作添加断言（特别是页面跳转、输入确认等）
- 断言应基于常见 UI 行为预期
- 用例名称建议：$name"""

        val body = JsonObject().apply {
            addProperty("model", config.modelName)
            addProperty("temperature", 0.2f)
            addProperty("max_tokens", 4096)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", SYSTEM_PROMPT)
                })
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", userContent)
                })
            })
        }

        val url = config.baseUrl.removeSuffix("/") + "/chat/completions"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            okHttpClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Ephemeral generate HTTP ${resp.code}: ${raw.take(300)}")
                    return@withContext null
                }
                parseOnly(raw, name)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ephemeral generate request failed", e)
            null
        }
    }

    /**
     * Generate test steps from conversation history **without persisting**.
     * Private helper used by [generate] internally.
     */
    private suspend fun generateFromConversation(
        messages: List<ChatMessage>,
        intent: String,
        name: String
    ): EphemeralGenerateResult? = withContext(Dispatchers.IO) {
        val config = try {
            configRepository.configFlow.first()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load model config", e)
            return@withContext null
        }

        val conversationSummary = buildConversationSummary(messages)
        if (conversationSummary.isBlank()) {
            Log.w(TAG, "Conversation summary is empty, nothing to generate from")
            return@withContext null
        }

        val userContent = buildUserPrompt(conversationSummary, intent, name)

        val body = JsonObject().apply {
            addProperty("model", config.modelName)
            addProperty("temperature", 0.2f)
            addProperty("max_tokens", 4096)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", SYSTEM_PROMPT)
                })
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", userContent)
                })
            })
        }

        val url = config.baseUrl.removeSuffix("/") + "/chat/completions"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            okHttpClient.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Generate HTTP ${resp.code}: ${raw.take(300)}")
                    return@withContext null
                }
                parseOnly(raw, name)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Generate request failed", e)
            null
        }
    }

    /**
     * Build a concise, structured summary of the conversation for the LLM.
     * Includes user messages, assistant tool calls, and tool results.
     * Screenshots (base64) are replaced with [screenshot] markers.
     */
    private fun buildConversationSummary(messages: List<ChatMessage>): String {
        val sb = StringBuilder()
        for (msg in messages) {
            when (msg.role) {
                "user" -> {
                    val content = msg.content.take(500)
                    sb.appendLine("【用户】$content")
                }
                "assistant" -> {
                    if (!msg.toolCalls.isNullOrEmpty()) {
                        for (tc in msg.toolCalls) {
                            val argsStr = tc.function.arguments.take(300)
                            sb.appendLine("【助手调用工具】${tc.function.name}($argsStr)")
                        }
                    }
                    if (msg.content.isNotBlank()) {
                        val content = msg.content.take(300)
                        sb.appendLine("【助手】$content")
                    }
                }
                "tool" -> {
                    // Clean up base64 and long tool results
                    val content = msg.content
                        .replace(Regex("data:image/[^;]+;base64,[A-Za-z0-9+/=]+"), "[screenshot]")
                        .take(500)
                    sb.appendLine("【工具结果:${msg.toolName ?: ""}】$content")
                }
            }
        }
        return sb.toString().trim()
    }

    private fun buildUserPrompt(conversationSummary: String, intent: String, name: String): String {
        return """以下是用户与 AI 助手的对话记录：

---
$conversationSummary
---

测试意图：$intent

请根据以上对话，生成一个完整的测试用例。用例名称建议：$name

注意：
- 提取对话中实际执行的操作作为步骤
- 为关键操作添加断言（特别是页面跳转、输入确认等）
- 断言应基于对话中用户确认过的结果或助手的反馈"""
    }

    /**
     * Parse the LLM response JSON into steps (no persistence).
     * Returns null if parsing fails or no valid steps are found.
     */
    internal fun parseOnly(raw: String, fallbackName: String): EphemeralGenerateResult? {
        val content = try {
            val obj = JsonParser.parseString(raw).asJsonObject
            obj.getAsJsonArray("choices")?.get(0)?.asJsonObject
                ?.getAsJsonObject("message")?.get("content")?.asString
                ?: return null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse LLM response", e)
            return null
        }

        val jsonStr = extractJsonObject(content) ?: run {
            Log.w(TAG, "No JSON object found in LLM content: ${content.take(300)}")
            return null
        }

        return try {
            val root = JsonParser.parseString(jsonStr).asJsonObject
            val caseName = root.get("name")?.asString?.takeIf { it.isNotBlank() } ?: fallbackName
            val stepsArray = root.getAsJsonArray("steps") ?: return null

            val steps = mutableListOf<TestStep>()
            for (i in 0 until stepsArray.size()) {
                val stepObj = stepsArray[i].asJsonObject
                val toolName = stepObj.get("toolName")?.asString ?: continue
                val arguments = parseArguments(stepObj.getAsJsonObject("arguments"))
                val assertion = parseAssertion(stepObj.getAsJsonObject("assertion"))
                val expected = stepObj.get("expected")?.asString

                steps += TestStep(
                    toolName = toolName,
                    arguments = arguments,
                    assertion = assertion,
                    expected = expected
                )
            }

            if (steps.isEmpty()) {
                Log.w(TAG, "No valid steps parsed from LLM response")
                return null
            }

            val validSteps = steps.filter { isValidToolName(it.toolName) }
            if (validSteps.isEmpty()) {
                Log.w(TAG, "No valid tool names in generated steps")
                return null
            }

            EphemeralGenerateResult(name = caseName, steps = validSteps)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse generated test case", e)
            null
        }
    }

    internal fun parseArguments(argsObj: JsonObject?): Map<String, Any?> {
        if (argsObj == null) return emptyMap()
        val result = mutableMapOf<String, Any?>()
        for ((key, value) in argsObj.entrySet()) {
            result[key] = jsonElementToValue(value)
        }
        return result
    }

    internal fun parseAssertion(assertionObj: JsonObject?): TestAssertion? {
        if (assertionObj == null) return null
        val type = assertionObj.get("type")?.asString ?: return null
        val params = mutableMapOf<String, Any?>()
        val paramsObj = assertionObj.getAsJsonObject("params")
        if (paramsObj != null) {
            for ((key, value) in paramsObj.entrySet()) {
                params[key] = jsonElementToValue(value)
            }
        }
        return TestAssertion(type = type, params = params)
    }

    /** Convert a Gson JsonElement to a Kotlin value suitable for TestStep.arguments / TestAssertion.params. */
    internal fun jsonElementToValue(value: com.google.gson.JsonElement): Any? {
        return when {
            value.isJsonNull -> null
            value.isJsonPrimitive -> {
                val prim = value.asJsonPrimitive
                when {
                    prim.isBoolean -> prim.asBoolean
                    prim.isNumber -> prim.asNumber
                    prim.isString -> prim.asString
                    else -> value.toString()
                }
            }
            else -> value.toString()
        }
    }

    internal fun isValidToolName(name: String): Boolean {
        return name.startsWith("phone_") &&
            name !in setOf("phone_screenshot", "phone_get_ui_tree", "phone_adb_status",
                "phone_adb_connect", "phone_adb_disconnect", "phone_adb_pair", "phone_list_apps")
    }

    /**
     * Extract the first balanced `{...}` JSON object from text.
     * Handles code fences (```json ... ```) and prose wrapping.
     * Reuses the same brace-matching approach as [ScreenshotJudge.extractJsonObject].
     */
    internal fun extractJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escape) escape = false
                else if (c == '\\') escape = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return text.substring(start, i + 1) }
            }
        }
        return null
    }
}