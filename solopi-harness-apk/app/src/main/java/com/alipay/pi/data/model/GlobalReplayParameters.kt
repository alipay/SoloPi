package com.alipay.pi.data.model

import com.google.gson.JsonObject
import com.google.gson.JsonParser

data class GlobalReplayParameterResult(
    val parameters: Map<String, String> = emptyMap(),
    val error: String? = null
) {
    val isSuccess: Boolean get() = error == null
}

/** Validation and canonical JSON encoding shared by Settings and replay execution. */
object GlobalReplayParameters {
    const val MAX_PARAMETERS = 100
    const val MAX_NAME_CHARS = 80
    const val MAX_VALUE_CHARS = 4_096
    const val MAX_JSON_CHARS = 512 * 1024

    private val variableName = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    fun parse(json: String): GlobalReplayParameterResult {
        if (json.isBlank()) return GlobalReplayParameterResult()
        if (json.length > MAX_JSON_CHARS) {
            return GlobalReplayParameterResult(error = "全局参数 JSON 超过 $MAX_JSON_CHARS 个字符")
        }
        val root = runCatching { JsonParser.parseString(json) }.getOrElse {
            return GlobalReplayParameterResult(error = "全局参数不是有效 JSON: ${it.message}")
        }
        if (!root.isJsonObject) return GlobalReplayParameterResult(error = "全局参数必须是 JSON 对象")
        if (root.asJsonObject.size() > MAX_PARAMETERS) {
            return GlobalReplayParameterResult(error = "全局参数不能超过 $MAX_PARAMETERS 项")
        }
        val parameters = linkedMapOf<String, String>()
        for ((name, value) in root.asJsonObject.entrySet()) {
            if (!variableName.matches(name) || name.length > MAX_NAME_CHARS) {
                return GlobalReplayParameterResult(error = "无效的全局参数名: $name")
            }
            if (!value.isJsonPrimitive) {
                return GlobalReplayParameterResult(error = "全局参数 '$name' 必须是字符串、数字或布尔值")
            }
            val text = value.asString
            if (text.length > MAX_VALUE_CHARS) {
                return GlobalReplayParameterResult(error = "全局参数 '$name' 超过 $MAX_VALUE_CHARS 个字符")
            }
            parameters[name] = text
        }
        return GlobalReplayParameterResult(parameters = parameters)
    }

    fun validate(parameters: Map<String, String>): GlobalReplayParameterResult = parse(serialize(parameters))

    fun serialize(parameters: Map<String, String>): String = JsonObject().apply {
        parameters.forEach { (name, value) -> addProperty(name, value) }
    }.toString()

    fun canonicalizeOrNull(json: String): String? {
        val parsed = parse(json)
        return parsed.parameters.takeIf { parsed.isSuccess }?.let(::serialize)
    }
}
