package com.alipay.pi.testing

import com.google.gson.JsonParser

/** Strict parser for parameter variants supplied to a multi-case replay plan. */
object ReplayParameterSets {
    private const val MAX_VARIANTS = 100
    private const val MAX_KEYS = 100
    private const val MAX_VALUE_LENGTH = 10_000
    private val keyPattern = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    data class ParseResult(
        val variants: List<Map<String, String>> = emptyList(),
        val error: String? = null
    ) {
        val isSuccess: Boolean get() = error == null
    }

    data class CaseParseResult(
        val variantsByCase: Map<String, List<Map<String, String>>> = emptyMap(),
        val error: String? = null
    ) {
        val isSuccess: Boolean get() = error == null
    }

    fun parse(json: String): ParseResult {
        if (json.isBlank()) return ParseResult()
        val root = runCatching { JsonParser.parseString(json) }.getOrElse {
            return ParseResult(error = "参数变体 JSON 无效: ${it.message}")
        }
        if (!root.isJsonArray) return ParseResult(error = "参数变体必须是 JSON 对象数组")
        val array = root.asJsonArray
        if (array.isEmpty) return ParseResult(error = "参数变体数组不能为空")
        if (array.size() > MAX_VARIANTS) return ParseResult(error = "参数变体不能超过 $MAX_VARIANTS 组")
        val variants = array.mapIndexed { index, element ->
            if (!element.isJsonObject) return ParseResult(error = "参数变体[$index] 必须是对象")
            val fields = element.asJsonObject.entrySet()
            if (fields.size > MAX_KEYS) return ParseResult(error = "参数变体[$index] 字段不能超过 $MAX_KEYS 个")
            buildMap {
                fields.forEach { (key, value) ->
                    if (!keyPattern.matches(key)) {
                        return ParseResult(error = "参数变体[$index] 的字段 '$key' 不是合法变量名")
                    }
                    if (!value.isJsonPrimitive) {
                        return ParseResult(error = "参数变体[$index].$key 只能是字符串、数字或布尔值")
                    }
                    val resolved = value.asString
                    if (resolved.length > MAX_VALUE_LENGTH) {
                        return ParseResult(error = "参数变体[$index].$key 超过长度限制")
                    }
                    put(key, resolved)
                }
            }
        }
        return ParseResult(variants = variants)
    }

    /** Parse an exact, self-contained parameter snapshot keyed by case id. */
    fun parseByCase(json: String, caseIds: List<String>): CaseParseResult {
        if (json.isBlank()) return CaseParseResult(error = "逐用例参数快照不能为空")
        if (caseIds.isEmpty() || caseIds.toSet().size != caseIds.size) {
            return CaseParseResult(error = "用例 id 必须非空且不能重复")
        }
        val root = runCatching { JsonParser.parseString(json) }.getOrElse {
            return CaseParseResult(error = "逐用例参数快照 JSON 无效: ${it.message}")
        }
        if (!root.isJsonObject) return CaseParseResult(error = "逐用例参数快照必须是 JSON 对象")
        val caseObject = root.asJsonObject
        if (caseObject.keySet() != caseIds.toSet()) {
            return CaseParseResult(error = "参数快照用例与请求用例不一致")
        }
        val resolved = linkedMapOf<String, List<Map<String, String>>>()
        caseIds.forEach { caseId ->
            val parsed = parse(caseObject.get(caseId)?.toString().orEmpty())
            if (!parsed.isSuccess || parsed.variants.isEmpty()) {
                return CaseParseResult(error = "用例 '$caseId': ${parsed.error ?: "参数变体不能为空"}")
            }
            resolved[caseId] = parsed.variants
        }
        return CaseParseResult(variantsByCase = resolved)
    }
}
