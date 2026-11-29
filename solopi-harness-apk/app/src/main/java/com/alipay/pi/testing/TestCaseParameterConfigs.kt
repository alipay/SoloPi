package com.alipay.pi.testing

import com.alipay.pi.data.model.TestCaseParameterConfig
import com.alipay.pi.data.model.TestCaseParameterDefinition
import com.alipay.pi.data.model.TestCaseParameterMode
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Validation and deterministic expansion for persisted SoloPi-compatible case parameters. */
object TestCaseParameterConfigs {
    const val DEFAULT_JSON =
        "{\"definitions\":[],\"mode\":\"default\",\"separateValues\":{},\"unionValues\":[]}"

    private const val MAX_DEFINITIONS = 100
    private const val MAX_VARIANTS = 100
    private const val MAX_DESCRIPTION_LENGTH = 500
    private const val MAX_VALUE_LENGTH = 10_000
    private val variableName = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    data class Result(
        val config: TestCaseParameterConfig = TestCaseParameterConfig(),
        val variants: List<Map<String, String>> = emptyList(),
        val error: String? = null
    ) {
        val isSuccess: Boolean get() = error == null
    }

    fun decode(json: String): Result {
        if (json.isBlank() || json.trim() == "{}") return evaluate(TestCaseParameterConfig())
        val root = runCatching { JsonParser.parseString(json) }.getOrElse {
            return Result(error = "参数配置 JSON 无效: ${it.message}")
        }
        if (!root.isJsonObject) return Result(error = "参数配置必须是 JSON 对象")
        return decode(root.asJsonObject)
    }

    fun decode(root: JsonObject): Result {
        val definitionsNode = root.get("definitions")
        if (definitionsNode != null && !definitionsNode.isJsonArray) {
            return Result(error = "definitions 必须是数组")
        }
        val definitions = definitionsNode?.asJsonArray?.mapIndexed { index, element ->
            if (!element.isJsonObject) return Result(error = "参数定义[$index] 必须是对象")
            val value = element.asJsonObject
            val name = primitiveString(value, "name")
                ?: return Result(error = "参数定义[$index] 缺少 name")
            TestCaseParameterDefinition(
                name = name,
                description = primitiveString(value, "description").orEmpty(),
                defaultValue = primitiveString(value, "defaultValue").orEmpty()
            )
        }.orEmpty()

        val mode = primitiveString(root, "mode") ?: TestCaseParameterMode.DEFAULT
        val separateNode = root.get("separateValues")
        if (separateNode != null && !separateNode.isJsonObject) {
            return Result(error = "separateValues 必须是对象")
        }
        val separate = linkedMapOf<String, List<String>>()
        separateNode?.asJsonObject?.entrySet()?.forEach { (key, element) ->
            if (!element.isJsonArray) return Result(error = "独立参数 '$key' 必须是数组")
            val values = element.asJsonArray.mapIndexed { index, value ->
                primitiveValue(value) ?: return Result(error = "独立参数 '$key'[$index] 必须是字符串、数字或布尔值")
            }
            separate[key] = values
        }

        val unionNode = root.get("unionValues")
        if (unionNode != null && !unionNode.isJsonArray) {
            return Result(error = "unionValues 必须是数组")
        }
        val union = unionNode?.asJsonArray?.mapIndexed { rowIndex, element ->
            if (!element.isJsonObject) return Result(error = "联合参数[$rowIndex] 必须是对象")
            buildMap {
                element.asJsonObject.entrySet().forEach { (key, value) ->
                    val resolved = primitiveValue(value)
                        ?: return Result(error = "联合参数[$rowIndex].$key 必须是字符串、数字或布尔值")
                    put(key, resolved)
                }
            }
        }.orEmpty()

        return evaluate(TestCaseParameterConfig(definitions, mode, separate, union))
    }

    fun evaluate(config: TestCaseParameterConfig): Result {
        val normalized = config.copy(
            definitions = config.definitions.map {
                it.copy(name = it.name.trim(), description = it.description.trim())
            },
            mode = config.mode.trim().lowercase(),
            separateValues = config.separateValues.mapKeys { it.key.trim() }
        )
        validate(normalized)?.let { return Result(error = it) }
        val variants = runCatching { expand(normalized) }.getOrElse {
            return Result(error = it.message ?: "参数组合展开失败")
        }
        return Result(config = normalized, variants = variants)
    }

    fun defaultVariables(config: TestCaseParameterConfig): Map<String, String> =
        config.definitions.associateTo(linkedMapOf()) { it.name to it.defaultValue }

    private fun validate(config: TestCaseParameterConfig): String? {
        if (config.mode !in setOf(
                TestCaseParameterMode.DEFAULT,
                TestCaseParameterMode.SEPARATE,
                TestCaseParameterMode.UNION
            )
        ) return "不支持的参数模式 '${config.mode}'"
        if (config.definitions.size > MAX_DEFINITIONS) return "参数定义不能超过 $MAX_DEFINITIONS 个"
        val names = linkedSetOf<String>()
        config.definitions.forEachIndexed { index, definition ->
            if (!variableName.matches(definition.name)) {
                return "参数定义[$index] 的名称 '${definition.name}' 不是合法变量名"
            }
            if (!names.add(definition.name)) return "参数名 '${definition.name}' 重复"
            if (definition.description.length > MAX_DESCRIPTION_LENGTH) {
                return "参数 '${definition.name}' 的描述超过长度限制"
            }
            if (definition.defaultValue.length > MAX_VALUE_LENGTH) {
                return "参数 '${definition.name}' 的默认值超过长度限制"
            }
        }
        val unknownSeparate = config.separateValues.keys.firstOrNull { it !in names }
        if (unknownSeparate != null) return "独立参数 '$unknownSeparate' 没有对应定义"
        config.separateValues.forEach { (key, values) ->
            if (values.size > MAX_VARIANTS) return "独立参数 '$key' 的候选值不能超过 $MAX_VARIANTS 个"
            if (values.any { it.length > MAX_VALUE_LENGTH }) return "独立参数 '$key' 的候选值超过长度限制"
        }
        if (config.unionValues.size > MAX_VARIANTS) return "联合参数不能超过 $MAX_VARIANTS 组"
        config.unionValues.forEachIndexed { rowIndex, row ->
            if (row.size > MAX_DEFINITIONS) return "联合参数[$rowIndex] 字段过多"
            row.forEach { (key, value) ->
                if (key !in names) return "联合参数[$rowIndex].$key 没有对应定义"
                if (value.length > MAX_VALUE_LENGTH) return "联合参数[$rowIndex].$key 超过长度限制"
            }
        }
        if (config.mode != TestCaseParameterMode.DEFAULT && config.definitions.isEmpty()) {
            return "启用参数组合前请先添加参数定义"
        }
        if (config.mode == TestCaseParameterMode.UNION && config.unionValues.isEmpty()) {
            return "联合参数模式至少需要一组参数"
        }
        return null
    }

    private fun expand(config: TestCaseParameterConfig): List<Map<String, String>> {
        val defaults = defaultVariables(config)
        return when (config.mode) {
            TestCaseParameterMode.DEFAULT -> listOf(defaults)
            TestCaseParameterMode.UNION -> config.unionValues.map { defaults + it }
            TestCaseParameterMode.SEPARATE -> {
                var variants = listOf(linkedMapOf<String, String>())
                config.definitions.forEach { definition ->
                    val values = config.separateValues[definition.name]
                        ?.takeIf { it.isNotEmpty() }
                        ?: listOf(definition.defaultValue)
                    require(variants.size * values.size <= MAX_VARIANTS) {
                        "独立参数展开后不能超过 $MAX_VARIANTS 组"
                    }
                    variants = variants.flatMap { existing ->
                        values.map { value -> LinkedHashMap(existing).apply { put(definition.name, value) } }
                    }
                }
                variants
            }
            else -> error("validated mode expected")
        }
    }

    private fun primitiveString(root: JsonObject, key: String): String? {
        val value = root.get(key) ?: return null
        return primitiveValue(value)
    }

    private fun primitiveValue(value: com.google.gson.JsonElement): String? {
        if (!value.isJsonPrimitive) return null
        val primitive = value.asJsonPrimitive
        if (!primitive.isString && !primitive.isNumber && !primitive.isBoolean) return null
        return primitive.asString
    }
}
