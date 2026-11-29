package com.alipay.pi.testing

import android.util.Log
import com.alipay.pi.data.repository.ConfigRepository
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
 * Sends a single non-streaming multimodal chat request asking the model to judge whether a
 * screenshot satisfies an expectation, returning a structured {passed, reason} verdict.
 *
 * Used by both [com.alipay.pi.skill.builtin.TestAssertionSkill] (live Agent-call path) and
 * [com.alipay.pi.testing.TestExecutionEngine] (replay assertion path) for the
 * `screenshot_judge` / `assert_screenshot` assertion type.
 *
 * The request is a plain OpenAI-compatible /chat/completions call with the screenshot encoded
 * as a data:image/png;base64,... image_url content part — the same format ChatRepository uses
 * for multimodal messages. We use a low temperature and instruct the model to reply with JSON
 * only. Any transport/config/parse ambiguity is returned as UNKNOWN and therefore blocks the
 * assertion; an unavailable judge must never silently turn into a passing quality gate.
 */
@Singleton
class ScreenshotJudge @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val configRepository: ConfigRepository,
    private val gson: Gson
) {
    companion object {
        private const val TAG = "ScreenshotJudge"
        private const val PROMPT = """你是 UI 测试断言助手。我会给你一张手机屏幕截图和一句期望描述。
请判断截图中是否符合该期望，并**只**回复一个 JSON 对象，不要有任何额外文字：
{"status": "PASS/FAIL/UNKNOWN", "reason": "简短说明依据，中文"}

判断要点：
- 严格基于截图可见内容判断，不要臆测。
- 如果期望明确达成，status=PASS。
- 如果期望明确未达成，status=FAIL 并在 reason 说明缺了什么。
- 如果截图无法判定（如期望模糊、截图空白），status=UNKNOWN。"""
    }

    enum class VerdictStatus { PASS, FAIL, UNKNOWN }

    data class Verdict(val status: VerdictStatus, val reason: String?, val raw: String?) {
        val passed: Boolean get() = status == VerdictStatus.PASS
        val conclusive: Boolean get() = status != VerdictStatus.UNKNOWN
    }

    /**
     * @param screenshotDataUri a "data:image/png;base64,..." URI from the phone_screenshot tool
     * @param expectation human-readable description of what should be visible
     */
    suspend fun judge(screenshotDataUri: String, expectation: String): Verdict =
        withContext(Dispatchers.IO) {
            val config = try {
                configRepository.configFlow.first()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load model config", e)
                return@withContext unknown("无法加载模型配置", null)
            }

            val userContent = JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "text")
                    addProperty("text", "期望：$expectation\n\n请判断下面这张截图是否符合期望。")
                })
                add(JsonObject().apply {
                    addProperty("type", "image_url")
                    add("image_url", JsonObject().apply {
                        addProperty("url", screenshotDataUri)
                    })
                })
            }

            val body = JsonObject().apply {
                addProperty("model", config.modelName)
                addProperty("temperature", 0.1f)
                addProperty("max_tokens", 512)
                add("messages", JsonArray().apply {
                    add(JsonObject().apply {
                        addProperty("role", "system")
                        addProperty("content", PROMPT)
                    })
                    add(JsonObject().apply {
                        addProperty("role", "user")
                        add("content", userContent)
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
                        Log.w(TAG, "judge HTTP ${resp.code}: ${raw.take(300)}")
                        return@withContext unknown("视觉判定请求失败(HTTP ${resp.code})", raw.take(300))
                    }
                    parseVerdict(raw)
                }
            } catch (e: Exception) {
                Log.w(TAG, "judge request failed", e)
                unknown("视觉判定异常: ${e.message}", null)
            }
        }

    /** Extract assistant content text from the OpenAI response, then parse {passed,reason}. */
    private fun parseVerdict(raw: String): Verdict {
        val content = try {
            val obj = JsonParser.parseString(raw).asJsonObject
            obj.getAsJsonArray("choices")?.get(0)?.asJsonObject
                ?.getAsJsonObject("message")?.get("content")?.asString
                ?: return unknown("视觉判定响应无 content", raw.take(300))
        } catch (e: Exception) {
            Log.w(TAG, "parseVerdict failed to read content", e)
            return unknown("视觉判定响应解析失败", raw.take(300))
        }
        return ScreenshotVerdictParser.parse(content)
    }

    /**
     * The model is told to reply JSON-only, but some models wrap it in prose or code fences.
     * Find the first {...} block and parse it. Legacy {passed:boolean} remains compatible.
     */
    private fun unknown(reason: String, raw: String?) = Verdict(VerdictStatus.UNKNOWN, reason, raw)
}

internal object ScreenshotVerdictParser {
    fun parse(content: String): ScreenshotJudge.Verdict {
        val jsonStr = extractJsonObject(content) ?: return unknown(
            "模型未返回结构化结果: ${content.take(150)}",
            content.take(300)
        )
        return try {
            val o = JsonParser.parseString(jsonStr).asJsonObject
            val status = o.get("status")?.asString?.uppercase()?.let {
                runCatching { ScreenshotJudge.VerdictStatus.valueOf(it) }.getOrNull()
            } ?: o.get("passed")?.takeIf { it.isJsonPrimitive }?.asBoolean?.let {
                if (it) ScreenshotJudge.VerdictStatus.PASS else ScreenshotJudge.VerdictStatus.FAIL
            } ?: ScreenshotJudge.VerdictStatus.UNKNOWN
            val reason = o.get("reason")?.asString
            ScreenshotJudge.Verdict(
                status,
                reason ?: if (status == ScreenshotJudge.VerdictStatus.UNKNOWN) "视觉判定缺少明确状态" else null,
                content.take(300)
            )
        } catch (_: Exception) {
            unknown("视觉判定 JSON 解析失败: ${content.take(150)}", content.take(300))
        }
    }

    private fun unknown(reason: String, raw: String?) = ScreenshotJudge.Verdict(
        ScreenshotJudge.VerdictStatus.UNKNOWN,
        reason,
        raw
    )

    private fun extractJsonObject(text: String): String? {
        // Brace-match the first {...} block. Tolerates code fences (```json ... ```) and prose
        // wrapping without needing a regex — keeps this robust across Android's ICU regex engine.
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
