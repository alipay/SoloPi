package com.alipay.pi.testing

import com.alipay.pi.data.model.TestAssertion
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.text.Normalizer
import java.util.Locale

/**
 * Stateless evaluator for [TestAssertion] against a UI tree snapshot produced by the
 * `phone_get_ui_tree` tool. Pure logic, shared by [TestExecutionEngine] (replay path) and
 * [com.alipay.pi.skill.builtin.TestAssertionSkill] (live Agent-call path) so the two never
 * diverge in judgement.
 *
 * The accessibility path (primary) returns a JSON wrapper
 * `{success, message: <indented text tree>, method}` where the text tree looks like:
 *   [TextView id=foo clickable bounds=0,0,200,80] text="hello" desc="greeting"
 * ADB/shell fallbacks may return raw text or uiautomator XML. To stay robust across all
 * formats, the evaluator unwraps `message` when present then does substring matching against
 * the rendered text. This is intentionally tolerant: a wrong format degrades to "not found"
 * rather than crashing.
 *
 * Supported [TestAssertion.type] values:
 *  - element_exists / element_gone  : locator (text/resourceId/contentDescription) presence
 *  - text_contains / text_matches   : aggregate screen text containment / regex
 *  - tool_success                   : passes iff the prior tool did not error
 *
 * screenshot_judge is intentionally NOT handled here — it needs an LLM and is decided by the
 * caller (assert_screenshot tool) before/instead of calling this evaluator.
 */
object TestAssertionEvaluator {

    data class Verdict(
        val passed: Boolean,
        val reason: String?,
        val observed: String? = null
    )

    fun evaluate(
        assertion: TestAssertion,
        uiTreeRaw: String?,
        priorToolErrored: Boolean,
        priorToolContent: String
    ): Verdict {
        val tree = unwrapMessage(uiTreeRaw)
        return when (assertion.type) {
            "element_exists", "element_gone" -> {
                val expectPresent = assertion.type == "element_exists"
                val found = tree != null && locateInText(tree, assertion.params)
                val passed = found == expectPresent
                Verdict(
                    passed = passed,
                    reason = if (passed) null
                        else "expected element ${if (expectPresent) "present" else "absent"} but was ${if (found) "present" else "absent"}"
                )
            }
            "text_contains", "text_matches" -> {
                val needle = assertion.params["text"]?.toString()
                    ?: assertion.params["pattern"]?.toString()
                    ?: ""
                val passed = when (assertion.type) {
                    "text_contains" -> needle.isNotBlank() && tree != null &&
                        normalizedContains(tree, needle)
                    "text_matches" -> needle.isNotBlank() && tree != null && runCatching {
                        Regex(needle, RegexOption.IGNORE_CASE).containsMatchIn(tree)
                    }.getOrDefault(false)
                    else -> false
                }
                Verdict(
                    passed = passed,
                    reason = if (passed) null else "text condition '$needle' not satisfied on screen"
                )
            }
            "tool_success" -> {
                val passed = !priorToolErrored
                Verdict(passed = passed, reason = if (passed) null else priorToolContent)
            }
            else -> Verdict(
                passed = false,
                reason = "unsupported assertion type '${assertion.type}'",
                observed = "assertion was not evaluated"
            )
        }
    }

    /**
     * The accessibility path wraps the tree as `{success,message,method}`. If [raw] parses as
     * such a JSON object, return its `message` string; otherwise return [raw] as-is so ADB/shell
     * raw text/XPath/XML outputs still feed substring matching.
     */
    private fun unwrapMessage(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return try {
            val parsed = JsonParser.parseString(raw)
            if (parsed.isJsonObject) {
                val obj = parsed.asJsonObject
                obj.get("message")?.asString ?: raw
            } else raw
        } catch (e: Exception) {
            raw
        }
    }

    /**
     * Substring-based locator matching against the rendered tree text. Tolerant of both the
     * accessibility text-tree format (`[Class id=foo] text="x" desc="y"`) and the uiautomator
     * XML fallback (`text="x" resource-id="foo" content-desc="y"`):
     *  - text                → tree contains `text="X"`
     *  - resourceId          → tree contains `id=X` (text tree) or `resource-id="X"` (XML)
     *  - contentDescription  → tree contains `desc="X"` (text tree) or `content-desc="X"` (XML)
     * At least one locator must be provided; all provided locators must match.
     */
    fun locateInText(tree: String, params: Map<String, Any?>): Boolean {
        val text = params["text"]?.toString()
        val resId = params["resourceId"]?.toString() ?: params["resource_id"]?.toString()
        val desc = params["contentDescription"]?.toString() ?: params["content_description"]?.toString()
        if (text == null && resId == null && desc == null) return false
        val matchesText = text == null || normalizedContains(tree, text)
        val matchesId = resId == null ||
            tree.contains("id=$resId", ignoreCase = true) ||
            tree.contains("resource-id=\"$resId\"", ignoreCase = true)
        val matchesDesc = desc == null ||
            tree.contains("desc=\"$desc\"", ignoreCase = true) ||
            tree.contains("content-desc=\"$desc\"", ignoreCase = true)
        return matchesText && matchesId && matchesDesc
    }

    internal fun normalizedContains(haystack: String, needle: String): Boolean {
        val normalizedNeedle = normalizeText(needle)
        return normalizedNeedle.isNotBlank() && normalizeText(haystack).contains(normalizedNeedle)
    }

    internal fun normalizeText(value: String): String = Normalizer
        .normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(Regex("[\\p{Z}\\s\\p{P}\\p{S}]+"), "")
}
