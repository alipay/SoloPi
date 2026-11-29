package com.alipay.pi.testing

import com.alipay.pi.data.model.TestCaseParameterConfig
import com.alipay.pi.data.model.TestCaseParameterDefinition
import com.alipay.pi.data.model.TestCaseParameterMode
import com.alipay.pi.data.model.TestStep
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

/** Converts exported SoloPi RecordCaseInfo JSON into SoloPi-AI's deterministic test model. */
internal object SoloPiCaseConverter {
    data class ConvertedCase(
        val name: String,
        val intent: String,
        val targetPackage: String?,
        val parameterConfig: TestCaseParameterConfig,
        val steps: List<TestStep>,
        val generatedStepIds: Set<String> = emptySet()
    )

    data class ConversionResult(
        val cases: List<ConvertedCase> = emptyList(),
        val error: String? = null
    ) {
        val isSuccess: Boolean get() = error == null
    }

    fun looksLikeLegacyCase(value: JsonObject): Boolean =
        value.get("caseName")?.isJsonPrimitive == true && value.has("operationLog")

    fun convert(json: String, aesSeed: String = LegacySoloPiCrypto.DEFAULT_SEED): ConversionResult {
        if (!ImportJsonDepth.isAllowed(json)) return ConversionResult(error = "JSON 嵌套过深或结构不完整")
        val root = runCatching { JsonParser.parseString(json.trim()) }.getOrElse {
            return ConversionResult(error = "JSON 解析失败: ${it.message}")
        }
        val objects = when {
            root.isJsonObject -> listOf(root.asJsonObject)
            root.isJsonArray -> root.asJsonArray.mapIndexed { index, element ->
                if (!element.isJsonObject) {
                    return ConversionResult(error = "用例[$index] 必须是 JSON 对象")
                }
                element.asJsonObject
            }
            else -> return ConversionResult(error = "根节点必须是用例对象或用例数组")
        }
        if (objects.isEmpty()) return ConversionResult(error = "导入文件没有用例")
        return convert(objects, aesSeed)
    }

    fun convert(
        objects: List<JsonObject>,
        aesSeed: String = LegacySoloPiCrypto.DEFAULT_SEED
    ): ConversionResult {
        val cases = mutableListOf<ConvertedCase>()
        objects.forEachIndexed { caseIndex, value ->
            if (!looksLikeLegacyCase(value)) {
                return ConversionResult(error = "用例[$caseIndex] 不是 SoloPi RecordCaseInfo")
            }
            val settings = parseLegacySettings(value, caseIndex)
            if (settings.error != null) return ConversionResult(error = settings.error)
            val targetPackage = settings.overridePackage
                ?: value.string("targetAppPackage")
            val log = parseOperationLog(value, caseIndex)
            if (log.error != null) return ConversionResult(error = log.error)
            val convertedByLegacyStep = mutableListOf<List<TestStep>>()
            val generatedStepIds = mutableSetOf<String>()
            log.steps.forEachIndexed { stepIndex, step ->
                val id = step.string("stepId")?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().also { generatedStepIds.add(it) }
                val converted = convertStep(
                    source = step,
                    targetPackage = targetPackage,
                    aesSeed = aesSeed,
                    stepId = id
                )
                if (converted.error != null) {
                    return ConversionResult(error = "用例[$caseIndex] 步骤[$stepIndex]: ${converted.error}")
                }
                convertedByLegacyStep += converted.steps
            }
            val providerAwareSteps = applyLegacyProviderState(
                sourceSteps = log.steps,
                convertedSteps = convertedByLegacyStep,
                aesSeed = aesSeed
            )
            val modeAwareSteps = applyLegacyLocatorMode(log.steps, providerAwareSteps)
            val scopedSteps = adjustControlScopes(modeAwareSteps)
                ?: return ConversionResult(error = "用例[$caseIndex] 控制流 scope 超出步骤范围")
            val convertedSteps = if (settings.initialMode != null && scopedSteps.isNotEmpty()) {
                val setup = TestStep(toolName = ReplayControlFlow.CHANGE_MODE, arguments = mapOf("mode" to settings.initialMode))
                generatedStepIds.add(setup.id)
                listOf(setup) + scopedSteps
            } else scopedSteps
            cases += ConvertedCase(
                name = value.string("caseName")?.ifBlank { "SoloPi 导入用例" } ?: "SoloPi 导入用例",
                intent = value.string("caseDesc").orEmpty(),
                targetPackage = targetPackage,
                parameterConfig = settings.parameterConfig,
                steps = convertedSteps,
                generatedStepIds = generatedStepIds
            )
        }
        return ConversionResult(cases = cases)
    }

    private data class LegacySettings(
        val parameterConfig: TestCaseParameterConfig = TestCaseParameterConfig(),
        val overridePackage: String? = null,
        val initialMode: String? = null,
        val error: String? = null
    )

    private fun parseLegacySettings(value: JsonObject, caseIndex: Int): LegacySettings {
        val source = value.get("advanceSettings") ?: return LegacySettings()
        if (source.isJsonNull) return LegacySettings()
        val root = runCatching {
            when {
                source.isJsonObject -> source.asJsonObject
                source.isJsonPrimitive && source.asJsonPrimitive.isString && source.asString.isBlank() ->
                    return LegacySettings()
                source.isJsonPrimitive && source.asJsonPrimitive.isString -> {
                    require(ImportJsonDepth.isAllowed(source.asString)) { "advanceSettings 嵌套过深" }
                    JsonParser.parseString(source.asString).asJsonObject
                }
                else -> error("advanceSettings 必须是对象或 JSON 字符串")
            }
        }.getOrElse {
            return LegacySettings(error = "用例[$caseIndex] advanceSettings 无效: ${it.message}")
        }

        val modeNode = root.get("descriptorMode")
        if (modeNode != null && !modeNode.isJsonNull &&
            (!modeNode.isJsonPrimitive || !modeNode.asJsonPrimitive.isString)) {
            return LegacySettings(error = "用例[$caseIndex] advanceSettings.descriptorMode 必须是字符串")
        }
        val initialMode = modeNode?.takeUnless { it.isJsonNull }?.asString?.trim()?.takeIf { it.isNotEmpty() }
        if (initialMode != null && initialMode !in setOf("accessibilityMode", "captureMode")) {
            return LegacySettings(error = "用例[$caseIndex] 不支持的初始定位模式")
        }

        val definitionsNode = root.get("params")
        if (definitionsNode != null && !definitionsNode.isJsonNull && !definitionsNode.isJsonArray) {
            return LegacySettings(error = "用例[$caseIndex] advanceSettings.params 必须是数组")
        }
        val definitions = definitionsNode?.takeIf { it.isJsonArray }?.asJsonArray?.mapIndexed { index, element ->
            if (!element.isJsonObject) {
                return LegacySettings(error = "用例[$caseIndex] 参数定义[$index] 必须是对象")
            }
            val definition = element.asJsonObject
            val name = definition.string("paramName")
                ?: return LegacySettings(error = "用例[$caseIndex] 参数定义[$index] 缺少 paramName")
            TestCaseParameterDefinition(
                name = name,
                description = definition.string("paramDesc").orEmpty(),
                defaultValue = definition.string("paramDefaultValue").orEmpty()
            )
        }.orEmpty()

        val running = root.obj("runningParam")
        val config = if (running == null) {
            TestCaseParameterConfig(definitions = definitions)
        } else {
            val mode = when (running.string("mode")?.uppercase()) {
                "SEPARATE" -> TestCaseParameterMode.SEPARATE
                "UNION" -> TestCaseParameterMode.UNION
                else -> return LegacySettings(error = "用例[$caseIndex] 参数运行模式无效")
            }
            val rowsNode = running.get("paramList")
            if (rowsNode == null || !rowsNode.isJsonArray) {
                return LegacySettings(error = "用例[$caseIndex] runningParam.paramList 必须是数组")
            }
            val rows = rowsNode.asJsonArray.mapIndexed { rowIndex, element ->
                if (!element.isJsonObject) {
                    return LegacySettings(error = "用例[$caseIndex] 参数组[$rowIndex] 必须是对象")
                }
                buildMap {
                    element.asJsonObject.entrySet().forEach { (key, raw) ->
                        if (!raw.isJsonPrimitive) {
                            return LegacySettings(error = "用例[$caseIndex] 参数组[$rowIndex].$key 必须是基础值")
                        }
                        put(key, raw.asString)
                    }
                }
            }
            if (mode == TestCaseParameterMode.SEPARATE) {
                val values = linkedMapOf<String, List<String>>()
                rows.forEach { row ->
                    row.forEach { (key, raw) ->
                        values[key] = raw.split(',').map(String::trim)
                    }
                }
                TestCaseParameterConfig(definitions, mode, separateValues = values)
            } else {
                TestCaseParameterConfig(definitions, mode, unionValues = rows)
            }
        }
        val evaluated = TestCaseParameterConfigs.evaluate(config)
        if (!evaluated.isSuccess) {
            return LegacySettings(error = "用例[$caseIndex] 参数配置无效: ${evaluated.error}")
        }
        return LegacySettings(
            parameterConfig = evaluated.config,
            overridePackage = root.string("overrideApp")?.trim()?.takeIf { it.isNotEmpty() },
            initialMode = initialMode
        )
    }

    private data class ParsedLog(val steps: List<JsonObject> = emptyList(), val error: String? = null)

    private fun parseOperationLog(value: JsonObject, caseIndex: Int): ParsedLog {
        val source = value.get("operationLog")
            ?: return ParsedLog(error = "用例[$caseIndex] 缺少 operationLog")
        val log = runCatching {
            when {
                source.isJsonObject -> source.asJsonObject
                source.isJsonPrimitive && source.asJsonPrimitive.isString -> {
                    require(ImportJsonDepth.isAllowed(source.asString)) { "operationLog 嵌套过深" }
                    JsonParser.parseString(source.asString).asJsonObject
                }
                else -> error("operationLog 必须是对象或 JSON 字符串")
            }
        }.getOrElse { return ParsedLog(error = "用例[$caseIndex] operationLog 无效: ${it.message}") }
        val steps = log.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return ParsedLog(error = "用例[$caseIndex] operationLog 缺少 steps 数组")
        val objects = steps.mapIndexed { stepIndex, element ->
            if (!element.isJsonObject) {
                return ParsedLog(error = "用例[$caseIndex] 步骤[$stepIndex] 必须是对象")
            }
            element.asJsonObject
        }
        return ParsedLog(steps = objects)
    }

    private data class StepConversion(val steps: List<TestStep> = emptyList(), val error: String? = null)

    private fun applyLegacyLocatorMode(source: List<JsonObject>, converted: List<List<TestStep>>): List<List<TestStep>> {
        fun action(step: JsonObject): String? {
            val raw = step.obj("operationMethod")?.string("actionEnum") ?: return null
            return ACTION_NAMES[raw] ?: ACTION_NAMES[raw.lowercase()]
        }
        return source.mapIndexed { index, original ->
            val kind = action(original)
            val node = original.obj("operationNode")
            if (node == null || kind !in MODE_NODE_ACTIONS || converted[index].isEmpty()) return@mapIndexed converted[index]
            val mode = if (node.string("nodeType") == "CaptureTree") "captureMode" else "accessibilityMode"
            val behavior = when (kind) { "CLICK_IF_EXISTS" -> "optional"; "SLEEP_UNTIL" -> "wait"; else -> "required" }
            converted[index].mapIndexed { stepIndex, step ->
                if (stepIndex != 0) step else step.copy(arguments = step.arguments + mapOf(
                    "legacy_node_mode" to mode, "legacy_node_missing" to behavior
                ))
            }
        }
    }

    private fun applyLegacyProviderState(
        sourceSteps: List<JsonObject>,
        convertedSteps: List<List<TestStep>>,
        aesSeed: String
    ): List<List<TestStep>> {
        return sourceSteps.mapIndexed { index, source ->
            val method = source.obj("operationMethod")
            val params = method?.let { decodeParams(it, aesSeed).params }.orEmpty()
            convertedSteps[index].map { step ->
                val kind = when (params["targetAction"]) {
                    "startRecord", "stopRecord" -> "performance"
                    "startRecordScreen", "stopRecordScreen" -> "screen_recording"
                    else -> null
                } ?: return@map step
                val metadata = mutableMapOf<String, Any?>("legacy_provider_context" to kind)
                if (step.toolName == "start_performance_session" || step.toolName == "start_screen_recording") {
                    params["url"]?.takeIf(String::isNotBlank)?.let { metadata["legacy_provider_url"] = it }
                }
                step.copy(arguments = step.arguments + metadata)
            }
        }
    }

    private fun adjustControlScopes(converted: List<List<TestStep>>): List<TestStep>? {
        val hasDynamicScope = converted.flatten().any {
            it.toolName in setOf(ReplayControlFlow.IF, ReplayControlFlow.WHILE) &&
                (it.arguments["scope"] as? String)?.contains("\${") == true
        }
        val grouped = if (!hasDynamicScope) converted else converted.mapIndexed { index, steps ->
            steps.mapIndexed { part, step -> step.copy(arguments = step.arguments + mapOf(
                "legacy_group_index" to index, "legacy_group_part" to part, "legacy_group_size" to steps.size
            )) }
        }
        val adjusted = grouped.mapIndexed { legacyIndex, steps ->
            steps.map { step ->
                if (step.toolName !in setOf(ReplayControlFlow.IF, ReplayControlFlow.WHILE)) return@map step
                val dynamic = (step.arguments["scope"] as? String)?.takeIf { it.contains("\${") }
                if (dynamic != null) return@map step.copy(arguments = step.arguments + mapOf("scope" to 0, "legacy_scope_expr" to dynamic))
                val legacyScope = (step.arguments["scope"] as? Number)?.toInt()
                    ?: step.arguments["scope"]?.toString()?.toIntOrNull()
                    ?: return null
                if (legacyScope < 0 || legacyIndex + 1 + legacyScope > converted.size) return null
                val expandedScope = converted.subList(legacyIndex + 1, legacyIndex + 1 + legacyScope)
                    .sumOf(List<TestStep>::size)
                step.copy(arguments = step.arguments + ("scope" to expandedScope))
            }
        }
        return adjusted.flatten()
    }

    private fun convertStep(source: JsonObject, targetPackage: String?, aesSeed: String, stepId: String): StepConversion {
        val method = source.obj("operationMethod")
            ?: return StepConversion(error = "缺少 operationMethod")
        val rawAction = method.string("actionEnum")
            ?: return StepConversion(error = "缺少 operationMethod.actionEnum")
        val action = ACTION_NAMES[rawAction] ?: ACTION_NAMES[rawAction.lowercase()]
            ?: rawAction.takeIf { it in ACTION_NAMES.values }
            ?: return StepConversion(error = "不支持动作 '$rawAction'")
        NON_REPLAY_ACTIONS[action]?.let { replacement ->
            return StepConversion(error = "动作 '$rawAction' 不是用例回放步骤；$replacement")
        }
        val paramsResult = decodeParams(method, aesSeed)
        if (paramsResult.error != null) return StepConversion(error = paramsResult.error)
        val params = paramsResult.params
        val node = source.obj("operationNode")
        val rawAssistants = node?.get("assistantNodes")?.takeUnless { it.isJsonNull }
        if (rawAssistants != null && (!rawAssistants.isJsonArray || rawAssistants.asJsonArray.size() > 100))
            return StepConversion(error = "辅助节点列表无效或过长")
        val assistants = rawAssistants?.asJsonArray?.map { element ->
            if (!element.isJsonObject) return StepConversion(error = "辅助节点格式无效")
            val item = element.asJsonObject
            if (listOf("className", "resourceId", "text", "description").any { key ->
                    val value = item.get(key)
                    value != null && !value.isJsonNull && (!value.isJsonPrimitive || !value.asJsonPrimitive.isString)
                }) return StepConversion(error = "辅助节点字段无效")
            val heightValue = item.get("parentHeight")
            val height = if (heightValue == null || heightValue.isJsonNull) 0 else runCatching { heightValue.asBigDecimal.intValueExact() }.getOrNull()
            val klass = item.string("className")?.takeIf { it.isNotBlank() }
            if (height == null || height !in 0..100 || klass == null) return StepConversion(error = "辅助节点类名或层级无效")
            mapOf("className" to klass, "parentHeight" to height,
                "resourceId" to item.string("resourceId"), "text" to item.string("text"), "description" to item.string("description"))
        }.orEmpty()
        fun step(name: String, arguments: Map<String, Any?> = emptyMap(), suffix: String = "") = TestStep(
            id = if (suffix.isEmpty()) stepId else "$stepId-$suffix",
            toolName = name,
            arguments = arguments
        )

        fun locator(): Map<String, Any?> = buildMap {
            node?.string("text")?.takeIf { it.isNotEmpty() }?.let { put("text", it) }
            node?.string("resourceId")?.takeIf { it.isNotEmpty() }?.let { put("resource_id", it) }
            node?.string("description")?.takeIf { it.isNotEmpty() }?.let { put("desc", it) }
        }

        fun clickLocator(): Map<String, Any?> {
            val rawExtra = node?.obj("extra")?.entrySet().orEmpty()
            val extra = rawExtra.filter { (_, value) ->
                value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.isNotEmpty()
            }
            val supportedExtra = setOf("className", "text", "description", "resourceId", "packageName", "xpath")
            val extraFields = extra.takeIf { entries -> entries.isNotEmpty() &&
                rawExtra.all { it.value.isJsonNull || (it.value.isJsonPrimitive && it.value.asJsonPrimitive.isString) } &&
                entries.all { it.key in supportedExtra && it.value.asString.length <= 4096 } }
                ?.associate { it.key to it.value.asString }
            val fields = locator() +
                (node?.string("xpath")?.takeIf { it.isNotBlank() }?.let { mapOf("legacy_xpath" to it) } ?: emptyMap()) +
                (node?.string("className")?.takeIf { it.isNotBlank() }?.let { mapOf("legacy_class_name" to it) } ?: emptyMap()) +
                (assistants.takeIf { it.isNotEmpty() }?.let { mapOf("legacy_assistant_nodes" to it) } ?: emptyMap()) +
                (extraFields?.let { mapOf("legacy_extra_fields" to it) } ?: emptyMap())
            val exactFields = if (fields.isEmpty()) fields else fields + buildMap {
                if (node?.string("text") == "") put("text", "")
                if (node?.string("description") == "") put("desc", "")
                if (node?.string("resourceId") == "") put("resource_id", "")
            }
            val base = if (exactFields.isEmpty()) exactFields else exactFields + mapOf("legacy_node" to true) +
                mapOf("legacy_accessibility_node" to (node?.string("nodeType") == "AccessibilityNodeTree")) +
                (if (node?.string("nodeType") != "CaptureTree" && action in setOf("CLICK", "LONG_CLICK", "MULTI_CLICK", "CLICK_AND_INPUT", "INPUT_SEARCH", "INPUT", "FOCUS"))
                    mapOf("legacy_search" to true) else emptyMap())
            val bounds = node?.obj("nodeBound") ?: node?.obj("bounds")
            val coordinates = listOf("left", "top", "right", "bottom").map { key ->
                runCatching { bounds?.get(key)?.asBigDecimal?.intValueExact() }.getOrNull()
            }
            val sizeParts = node?.obj("extra")?.string("screenSize")?.split(',')
            val sizeValues = sizeParts?.takeIf { it.size == 2 }?.map { it.trim().toIntOrNull() }
            val size = sizeValues?.takeIf { it.all { value -> value != null && value in 1..100_000 } }
                ?.let { requireNotNull(it[0]) to requireNotNull(it[1]) }
            if (base.isEmpty() || size == null || coordinates.any { it == null }) return base
            val (left, top, right, bottom) = coordinates.map { requireNotNull(it) }
            if (right <= left || bottom <= top) return base
            return base + mapOf("legacy_reference" to mapOf("left" to left, "top" to top, "right" to right, "bottom" to bottom,
                "screenWidth" to size.first, "screenHeight" to size.second))
        }

        fun mixedClickLocator(): Map<String, Any?> = clickLocator()

        fun assertionLocator(): Map<String, Any?> = clickLocator().mapKeys { (key, _) ->
            when (key) {
                "resource_id" -> "resourceId"
                "desc" -> "contentDescription"
                else -> key
            }
        }

        fun point(): Pair<Int, Int>? {
            val rawBounds = node?.get("nodeBound")?.takeUnless { it.isJsonNull }
                ?: node?.get("bounds")?.takeUnless { it.isJsonNull }
            if (rawBounds != null && !rawBounds.isJsonObject) return null
            val bounds = rawBounds?.asJsonObject
            val left = runCatching { bounds?.get("left")?.asBigDecimal?.intValueExact() }.getOrNull()
            val top = runCatching { bounds?.get("top")?.asBigDecimal?.intValueExact() }.getOrNull()
            val right = runCatching { bounds?.get("right")?.asBigDecimal?.intValueExact() }.getOrNull()
            val bottom = runCatching { bounds?.get("bottom")?.asBigDecimal?.intValueExact() }.getOrNull()
            if (left == null || top == null || right == null || bottom == null || right <= left || bottom <= top) {
                return if (bounds == null) parseAbsolutePoint(params["localClickPos"]) else null
            }
            if (left < 0 || top < 0) return null
            val raw = params["localClickPos"] ?: return ((left.toLong() + right) / 2).toInt() to ((top.toLong() + bottom) / 2).toInt()
            val factors = raw.split(',').map { it.trim().toDoubleOrNull() }
            if (factors.size != 2 || factors.any { it == null || !it.isFinite() || it !in 0.0..1.0 }) return null
            return (left + (right.toLong() - left) * factors[0]!!).toInt() to
                (top + (bottom.toLong() - top) * factors[1]!!).toInt()
        }

        fun pointArgs(extra: Map<String, Any?> = emptyMap()): Map<String, Any?>? {
            val raw = params["localClickPos"]
            if (raw?.contains("\${") == true) {
                val bounds = node?.get("nodeBound")?.takeUnless { it.isJsonNull }
                    ?: node?.get("bounds")?.takeUnless { it.isJsonNull }
                if (bounds == null) return mapOf("legacy_absolute_position" to raw) + extra
                if (!bounds.isJsonObject) return null
                val values = listOf("left", "top", "right", "bottom").map { key ->
                    runCatching { bounds.asJsonObject.get(key)?.asBigDecimal?.intValueExact() }.getOrNull()
                }
                if (values.any { it == null }) return null
                val (left, top, right, bottom) = values.map { it!! }
                if (left < 0 || top < 0 || right <= left || bottom <= top) return null
                return mapOf("legacy_bounded_position" to raw,
                    "legacy_coordinate_bounds" to "$left,$top,$right,$bottom") + extra
            }
            return point()?.let { (x, y) -> mapOf("x" to x, "y" to y) + extra }
        }

        fun requirePackage(): String? = targetPackage?.takeIf { it.isNotBlank() }
            ?: params["packageName"]?.takeIf { it.isNotBlank() }

        fun imageArguments(): Map<String, Any?>? {
            val extra = node?.obj("extra")
            val template = params["targetImage"]
                ?: extra?.string("captureImage")
                ?: return null
            val origin = params["originSize"] ?: extra?.string("originSize")
            val dimensions = origin?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            val position = (params["originPos"] ?: extra?.string("originPos"))
                ?.split(',')
                ?.mapNotNull { it.trim().toIntOrNull() }
                ?.takeIf { it.size == 4 }
                ?.let { values ->
                    val top = values[0]
                    val left = values[1]
                    val bottom = values[2]
                    val right = values[3]
                    if (left >= 0 && top >= 0 && right > left && bottom > top) {
                        mapOf("left" to left, "top" to top, "right" to right, "bottom" to bottom)
                    } else {
                        null
                    }
                }
            return buildMap {
                put("template_base64", template)
                put("threshold", 0.95)
                if (node?.string("nodeType") == "CaptureTree") put("legacy_capture_scale", true)
                if (dimensions?.size == 2 && dimensions.all { it > 0 }) {
                    put("source_screen_width", dimensions[0])
                    put("source_screen_height", dimensions[1])
                }
                if (position != null) put("template_origin", position)
            }
        }

        if (node?.string("nodeType") == "AccessibilityNodeTree" &&
            action in setOf("CLICK", "CLICK_QUICK", "LONG_CLICK", "MULTI_CLICK", "INPUT", "CLICK_AND_INPUT", "INPUT_SEARCH") &&
            clickLocator().isEmpty()) {
            return StepConversion(error = "无障碍节点动作没有可用定位信息，不能使用录制坐标")
        }

        fun relativePosition(raw: String?): Map<String, Any>? {
            if (raw == null) return mapOf("fraction_x" to 0.5, "fraction_y" to 0.5)
            if (raw.contains("\${")) return mapOf("legacy_local_position" to raw)
            val values = raw.split(',').map { it.trim().toDoubleOrNull() }
            if (values.size != 2 || values.any { it == null || !it.isFinite() || it !in 0.0..1.0 }) return null
            return mapOf("fraction_x" to values[0]!!, "fraction_y" to values[1]!!)
        }

        return when (action) {
            "CLICK", "CLICK_QUICK" -> {
                val loc = clickLocator()
                val image = imageArguments()
                if (node?.string("nodeType") == "CaptureTree" && image == null) return StepConversion(error = "截图点击缺少模板")
                val rawPosition = params["localClickPos"]
                if (rawPosition != null && (loc.isNotEmpty() || image != null)) {
                    val relative = relativePosition(rawPosition)
                    if (relative == null) {
                        StepConversion(error = "点击相对位置无效")
                    } else {
                        if (node?.string("nodeType") == "CaptureTree" && image != null) StepConversion(listOf(step("phone_click_image_at", image + relative)))
                        else if (loc.isNotEmpty()) StepConversion(listOf(step("phone_click_element_at", loc + relative)))
                        else StepConversion(listOf(step("phone_click_image_at", image!! + relative)))
                    }
                } else if (node?.string("nodeType") == "CaptureTree" && image != null) {
                    StepConversion(listOf(step("phone_click_image", image)))
                } else if (loc.containsKey("legacy_node")) StepConversion(listOf(step("phone_click_element_at", loc)))
                else if (loc.isNotEmpty()) StepConversion(listOf(step("phone_click_element", loc)))
                else if (image != null) StepConversion(listOf(step("phone_click_image", image)))
                else pointArgs()?.let { StepConversion(listOf(step("phone_click", it))) }
                    ?: StepConversion(error = "点击动作没有可用定位信息或坐标")
            }
            "CLICK_IF_EXISTS" -> {
                val loc = mixedClickLocator()
                val image = if (node?.string("nodeType") == "CaptureTree") imageArguments() else null
                if (node?.string("nodeType") == "CaptureTree" && image == null) return StepConversion(error = "截图可选点击缺少模板")
                val rawPosition = params["localClickPos"]
                if (rawPosition != null || image != null || loc.containsKey("legacy_node")) {
                    val relative = relativePosition(rawPosition)
                    if (relative == null) {
                        StepConversion(error = "可选点击相对位置无效")
                    } else {
                        when {
                            image != null -> StepConversion(listOf(step("phone_click_image_if_exists", image + relative)))
                            loc.isNotEmpty() -> StepConversion(listOf(step("phone_click_element_if_exists_at", loc + relative)))
                            else -> StepConversion(error = "可选点击没有可用定位信息")
                        }
                    }
                } else if (loc.isNotEmpty()) StepConversion(listOf(step("phone_click_if_exists", loc)))
                else StepConversion(error = "可选点击没有可用定位信息")
            }
            "LONG_CLICK" -> {
                val raw = params["text"]
                val duration: Any = if (raw?.contains("\${") == true) raw else raw?.toLongOrNull() ?: 2_000L
                val loc = mixedClickLocator()
                if (node?.string("nodeType") == "CaptureTree") {
                    val image = imageArguments() ?: return StepConversion(error = "截图长按缺少模板")
                    val position = relativePosition(params["localClickPos"])
                    if (position == null) {
                        StepConversion(error = "长按相对位置无效")
                    } else StepConversion(listOf(step("phone_long_click_image", image + position + mapOf("duration_ms" to duration))))
                } else if (loc.isNotEmpty()) {
                    val position = relativePosition(params["localClickPos"])
                    if (position == null) {
                        StepConversion(error = "长按相对位置无效")
                    } else StepConversion(listOf(step("phone_long_click_element", loc + position + mapOf("duration_ms" to duration))))
                } else pointArgs(mapOf("duration_ms" to duration))?.let { StepConversion(listOf(step("phone_long_click", it))) }
                    ?: StepConversion(error = "长按动作没有可用坐标")
            }
            "MULTI_CLICK" -> {
                val raw = params["text"] ?: return StepConversion(error = "多次点击需要整数次数")
                val count: Any = if (raw.contains("\${")) raw else raw.toIntOrNull()
                    ?: return StepConversion(error = "多次点击需要整数次数")
                val loc = mixedClickLocator()
                if (node?.string("nodeType") == "CaptureTree") {
                    val image = imageArguments() ?: return StepConversion(error = "截图多次点击缺少模板")
                    val position = relativePosition(params["localClickPos"])
                    if (position == null) {
                        StepConversion(error = "多次点击相对位置无效")
                    } else StepConversion(listOf(step("phone_multi_click_image", image + position + mapOf("count" to count))))
                } else if (loc.isNotEmpty()) {
                    val position = relativePosition(params["localClickPos"])
                    if (position == null) {
                        StepConversion(error = "多次点击相对位置无效")
                    } else StepConversion(listOf(step("phone_multi_click_element", loc + position + mapOf("count" to count))))
                } else pointArgs(mapOf("count" to count))?.let { StepConversion(listOf(step("phone_multi_click", it))) }
                    ?: StepConversion(error = "多次点击没有可用坐标")
            }
            "INPUT", "CLICK_AND_INPUT", "INPUT_SEARCH" -> {
                val text = params["text"] ?: if (action == "CLICK_AND_INPUT") ""
                    else return StepConversion(error = "输入动作缺少 text 参数")
                val loc = clickLocator()
                if (action == "INPUT" && loc.isNotEmpty() && node?.string("nodeType") != "CaptureTree") {
                    return StepConversion(listOf(step("phone_legacy_input_node", loc + mapOf("input_text" to text))))
                }
                val focusStep = run {
                    val image = if (node?.string("nodeType") == "CaptureTree") imageArguments() else null
                    if (node?.string("nodeType") == "CaptureTree" && image == null) return StepConversion(error = "截图输入缺少模板")
                    val rawPosition = params["localClickPos"]
                    val offset = if ((loc.isNotEmpty() || image != null) && rawPosition != null) relativePosition(rawPosition) else null
                    if ((loc.isNotEmpty() || image != null) && rawPosition != null && offset == null) {
                        return StepConversion(error = "输入点击相对位置无效")
                    }
                    when {
                        image != null && offset != null -> step("phone_click_image_at", image + offset, "focus")
                        image != null -> step("phone_click_image", image, "focus")
                        loc.isNotEmpty() && offset != null -> step("phone_click_element_at", loc + offset, "focus")
                        loc.containsKey("legacy_node") -> step("phone_click_element_at", loc, "focus")
                        loc.isNotEmpty() -> step("phone_click_element", loc, "focus")
                        else -> pointArgs()?.let { step("phone_click", it, "focus") }
                            ?: return StepConversion(error = "输入动作没有可用目标")
                    }
                }
                val steps = buildList {
                    if (focusStep != null) add(focusStep)
                    add(step("phone_legacy_replace_text", mapOf("text" to text), "input"))
                    if (action == "INPUT_SEARCH") add(step("phone_press_enter", mapOf("legacy_editor_text" to text), "enter"))
                    if (action != "INPUT" || node?.string("nodeType") == "CaptureTree" || loc.isEmpty()) {
                        add(step("phone_hide_keyboard_if_visible", suffix = "hide-ime"))
                    }
                }
                val guarded = if (action == "CLICK_AND_INPUT") steps.mapIndexed { index, item ->
                    if (index != 0) item else item.copy(arguments = item.arguments + mapOf(
                        "legacy_empty_input_text" to text, "legacy_empty_input_span" to steps.size
                    ))
                } else steps.mapIndexed { index, item ->
                    if (index != 0) item else item.copy(arguments = item.arguments + mapOf("legacy_input_group_span" to steps.size) +
                        if (action == "INPUT") mapOf("legacy_required_input_text" to text) else emptyMap())
                }
                StepConversion(guarded)
            }
            "INPUT_GLOBAL" -> params["text"]
                ?.let { StepConversion(listOf(step("phone_legacy_replace_text", mapOf("text" to it, "legacy_global_input" to true)))) }
                ?: StepConversion(error = "输入动作缺少 text 参数")
            "KEYBOARD_INPUT" -> params["text"]
                ?.let { StepConversion(listOf(step("phone_input_text", mapOf("text" to it, "legacy_keyboard" to true)))) }
                ?: StepConversion(error = "输入动作缺少 text 参数")
            "SCROLL_TO_BOTTOM", "SCROLL_TO_TOP", "SCROLL_TO_LEFT", "SCROLL_TO_RIGHT" -> {
                val loc = clickLocator()
                val image = if (node?.string("nodeType") == "CaptureTree" || loc.isEmpty()) imageArguments() else null
                if (loc.isEmpty() && image == null) return StepConversion(error = "节点滚动没有可用定位信息")
                val rawDistance = params["text"]
                val distance: Any = if (rawDistance?.contains("\${") == true) rawDistance else rawDistance?.toIntOrNull() ?: 100
                if (distance is Int && distance !in 1..1000) return StepConversion(error = "节点滚动距离不在支持范围")
                val rawPosition = params["localClickPos"]
                val dynamicPosition = rawPosition?.takeIf { it.contains("\${") }
                val relative = rawPosition?.takeIf { dynamicPosition == null }?.split(',')?.map { it.trim().toDoubleOrNull() }
                if (relative != null && (relative.size != 2 || relative.any { it == null || !it.isFinite() || it !in 0.0..1.0 })) {
                    return StepConversion(error = "节点滚动起点无效")
                }
                val direction = when (action) {
                    "SCROLL_TO_BOTTOM" -> "down"
                    "SCROLL_TO_TOP" -> "up"
                    "SCROLL_TO_LEFT" -> "left"
                    else -> "right"
                }
                StepConversion(listOf(step("phone_scroll", (image ?: loc) + mapOf("node_scope" to true, "direction" to direction,
                    "distance_percent" to distance, "duration_ms" to 300L) +
                    if (dynamicPosition != null) mapOf("legacy_node_scroll_position" to dynamicPosition)
                    else mapOf("node_fraction_x" to (relative?.get(0) ?: 0.5), "node_fraction_y" to (relative?.get(1) ?: 0.5)))))
            }
            "GLOBAL_SCROLL_TO_BOTTOM", "GLOBAL_SCROLL_TO_TOP", "GLOBAL_SCROLL_TO_LEFT", "GLOBAL_SCROLL_TO_RIGHT" -> {
                val rawDistance = params["scrollDistance"]?.toIntOrNull()
                val distance = if (rawDistance == null || rawDistance <= 0 || rawDistance >= 100) 40 else rawDistance.coerceIn(10, 90)
                val duration = params["ScrollTime"]?.toLongOrNull()?.takeIf { it > 0 } ?: 300L
                val dynamicDistance = params["scrollDistance"]?.takeIf { it.contains("\${") }
                val dynamicDuration = params["ScrollTime"]?.takeIf { it.contains("\${") }
                val direction = when (action) {
                    "GLOBAL_SCROLL_TO_BOTTOM" -> "down"
                    "GLOBAL_SCROLL_TO_TOP" -> "up"
                    "GLOBAL_SCROLL_TO_LEFT" -> "left"
                    else -> "right"
                }
                StepConversion(listOf(step("phone_scroll", buildMap {
                    put("direction", direction)
                    if (dynamicDistance != null) put("legacy_global_distance", dynamicDistance) else put("distance_percent", distance)
                    put("legacy_global_duration", dynamicDuration ?: duration)
                })))
            }
            "GESTURE", "GLOBAL_GESTURE" -> convertGesture(stepId, action, params,
                if (node?.string("nodeType") == "CaptureTree") imageArguments() else clickLocator())
            "GLOBAL_PINCH_IN", "GLOBAL_PINCH_OUT" -> convertPinch(stepId, action)
            "SLEEP_UNTIL" -> {
                val loc = clickLocator()
                val rawTimeout = params["text"] ?: return StepConversion(error = "等待元素需要整数毫秒参数")
                val timeout: Any = if (rawTimeout.contains("\${")) rawTimeout else rawTimeout.toLongOrNull()
                    ?: return StepConversion(error = "等待元素需要整数毫秒参数")
                val image = if (node?.string("nodeType") == "CaptureTree" || loc.isEmpty()) imageArguments() else null
                if (image != null) StepConversion(listOf(step("phone_wait_for_image", image + mapOf("legacy_timeout_ms" to timeout))))
                else if (loc.isEmpty()) StepConversion(error = "等待元素动作没有可用定位信息") else StepConversion(
                    listOf(
                        step(
                            "phone_reveal_and_wait_for_element",
                            loc + mapOf(
                                "should_exist" to true,
                                "legacy_timeout_ms" to timeout
                            )
                        )
                    )
                )
            }
            "ASSERT" -> {
                val expected = params["assertInputContent"]
                    ?: return StepConversion(error = "断言缺少 assertInputContent")
                val loc = clickLocator()
                if (loc.isEmpty()) StepConversion(error = "节点断言没有可用定位信息") else StepConversion(
                    listOf(
                        step(
                            ReplayControlFlow.ASSERT_NODE,
                            mapOf(
                                "expected" to expected,
                                "mode" to (params["assertMode"] ?: "assert_contain"),
                                "locator" to loc
                            )
                        )
                    )
                )
            }
            "ASSERT_TOAST" -> {
                val expected = params["assertInputContent"]
                    ?: return StepConversion(error = "Toast 断言缺少 assertInputContent")
                val rawMode = params["assertMode"] ?: "assert_contain"
                val dynamic = rawMode.contains("\${")
                val mode = if (dynamic) null else com.alipay.pi.service.accessibility.ToastMatchMode.fromLegacyName(rawMode)?.wireName
                    ?: return StepConversion(error = "不支持的 Toast 断言模式 '$rawMode'")
                StepConversion(
                    listOf(
                        step(
                            "phone_assert_toast",
                            mapOf(
                                "expected" to expected,
                                "mode" to mode,
                                "legacy_toast_mode" to rawMode.takeIf { dynamic },
                                "package_name" to targetPackage,
                                "timeout_ms" to 3_000,
                                "lookback_ms" to 3_000
                            ).filterValues { it != null }
                        )
                    )
                )
            }
            "BACK" -> StepConversion(listOf(step("phone_press_back")))
            "HOME" -> StepConversion(listOf(step("phone_press_home")))
            "RECENT_TASK" -> StepConversion(listOf(step("phone_press_recents")))
            "NOTIFICATION" -> StepConversion(listOf(step("phone_open_notifications")))
            "HANDLE_ALERT" -> StepConversion(listOf(step("phone_handle_alert", mapOf("legacy_alert" to true))))
            "HANDLE_PERMISSION_ALERT" -> StepConversion(listOf(step("phone_handle_alert", mapOf("legacy_permission" to true))))
            "HIDE_INPUT_METHOD" -> StepConversion(listOf(step("phone_hide_keyboard_if_visible", mapOf("legacy_required" to true))))
            "FOCUS" -> clickLocator().takeIf { it.isNotEmpty() }
                ?.let { StepConversion(listOf(step("phone_focus_element", it))) }
                ?: StepConversion(error = "聚焦动作没有可用定位信息")
            "JUMP_TO_PAGE" -> params["scheme"]
                ?.let { StepConversion(listOf(step("phone_open_scheme", mapOf("uri" to it)))) }
                ?: StepConversion(error = "页面跳转缺少 scheme 参数")
            "GENERATE_QR_CODE", "GENERATE_BAR_CODE" -> {
                val content = params["scheme"] ?: return StepConversion(error = "生成码动作缺少 scheme 参数")
                val format = if (action == "GENERATE_QR_CODE") {
                    "QR_CODE"
                } else {
                    params["codeType"]?.takeIf { it.contains("\${") } ?: legacyBarcodeFormat(params["codeType"])
                        ?: return StepConversion(error = "不支持的旧 SoloPi 条码类型 '${params["codeType"]}'")
                }
                StepConversion(listOf(step("phone_generate_barcode", mapOf("content" to content, "format" to format, "legacy_publish_gallery" to true) +
                    if (action == "GENERATE_BAR_CODE" && format.contains("\${")) mapOf("legacy_barcode_format" to true) else emptyMap())))
            }
            "RELOAD" -> StepConversion(listOf(step("phone_get_ui_tree")))
            "GOTO_INDEX" -> requirePackage()
                ?.let { StepConversion(listOf(step("phone_reload_app", mapOf("package_name" to it)))) }
                ?: StepConversion(error = "回到首页动作缺少目标包名")
            "KILL_PROCESS", "FORCE_STOP" -> requirePackage()
                ?.let { StepConversion(listOf(step("phone_force_stop_app", mapOf("package_name" to it)))) }
                ?: StepConversion(error = "停止应用动作缺少目标包名")
            "CLEAR_DATA" -> requirePackage()
                ?.let { target -> StepConversion(listOf(
                    step("phone_clear_app_data", mapOf("package_name" to target), "clear"),
                    step("phone_open_app", mapOf("package_name" to target), "open")
                )) }
                ?: StepConversion(error = "清除数据动作缺少目标包名")
            "EXECUTE_SHELL" -> params["text"]
                ?.let { StepConversion(listOf(step("phone_shell", mapOf("command" to it)))) }
                ?: StepConversion(error = "Shell 动作缺少命令")
            "SLEEP" -> {
                val raw = params["text"] ?: return StepConversion(error = "等待动作需要整数毫秒参数")
                val millis = raw.toLongOrNull()
                when {
                    millis != null -> StepConversion(listOf(step("phone_wait", mapOf("seconds" to millis.coerceAtLeast(500L) / 1000.0))))
                    raw.contains("\${") -> StepConversion(listOf(step("phone_wait", mapOf("legacy_millis" to raw))))
                    else -> StepConversion(error = "等待动作需要整数毫秒参数")
                }
            }
            "SCREENSHOT" -> params["text"]?.takeIf { it.isNotEmpty() }
                ?.let { StepConversion(listOf(step("phone_screenshot", mapOf("legacy_screenshot_name" to it)))) }
                ?: StepConversion(error = "截图动作缺少名称")
            "DEVICE_INFO" -> StepConversion(listOf(step("get_device_info")))
            "CLICK_BY_SCREENSHOT" -> imageArguments()
                ?.let { StepConversion(listOf(step("phone_click_image", it))) }
                ?: StepConversion(error = "截图点击缺少 targetImage/captureImage")
            "ASSERT_SCREENSHOT" -> imageArguments()
                ?.let { StepConversion(listOf(step("phone_assert_image", it))) }
                ?: StepConversion(error = "截图断言缺少 targetImage/captureImage")
            "OTHER_NODE", "OTHER_GLOBAL" -> when (params["targetAction"]) {
                "clickByScreenshot" -> imageArguments()
                    ?.let { StepConversion(listOf(step("phone_click_image", it))) }
                    ?: StepConversion(error = "截图点击缺少 targetImage/captureImage")
                "assertScreenshot" -> imageArguments()
                    ?.let { StepConversion(listOf(step("phone_assert_image", it))) }
                    ?: StepConversion(error = "截图断言缺少 targetImage/captureImage")
                "startRecord" -> requirePackage()
                    ?.let { target ->
                        val rawMetrics = params["checkList"]?.takeIf(String::isNotBlank)
                            ?: return StepConversion(error = "性能录制缺少 checkList")
                        val metricNames = if (rawMetrics.contains("\${")) rawMetrics else try {
                            PerformanceMetrics.parse(rawMetrics, requireNonEmptyEntries = true).joinToString(",")
                        } catch (e: IllegalArgumentException) {
                            return StepConversion(error = "不支持的性能指标列表: ${e.message}")
                        }
                        StepConversion(
                            listOf(
                                step(
                                    "start_performance_session",
                                    mapOf(
                                        "package" to target,
                                        "name" to "Legacy SoloPi performance: $metricNames",
                                        "items" to metricNames,
                                        "legacy_strict_items" to rawMetrics.contains("\${"),
                                        "sampling_policy" to "legacy_per_metric",
                                        "interval_ms" to 3_000
                                    )
                                )
                            )
                        )
                    }
                    ?: StepConversion(error = "性能录制动作缺少目标包名")
                "stopRecord" -> StepConversion(listOf(step("stop_performance_session")))
                "startRecordScreen" -> {
                    val keys = listOf("resolution", "INTENT_FRAME_RATE", "INTENT_VIDEO_BITRATE", "INTENT_EXCEPT_DIFF")
                    if (keys.any { params[it]?.contains("\${") == true }) {
                        if (keys.any { params[it].isNullOrBlank() }) return StepConversion(error = "录屏动作缺少参数")
                        return StepConversion(listOf(step("start_screen_recording", mapOf(
                            "name" to (params["title"]?.takeIf(String::isNotBlank) ?: "Legacy SoloPi response recording"),
                            "legacy_screen_config" to keys.associateWith { requireNotNull(params[it]) },
                            "wait_for_permission_seconds" to 60
                        ))))
                    }
                    val resolution = params["resolution"]?.let { Regex("^(\\d{1,4})[xX](\\d{1,4})$").matchEntire(it) }
                        ?: return StepConversion(error = "录屏动作缺少有效 resolution")
                    val dimensions = resolution.groupValues[1].toInt() to resolution.groupValues[2].toInt()
                    val frameRate = params["INTENT_FRAME_RATE"]?.toIntOrNull()
                        ?: return StepConversion(error = "录屏动作缺少有效帧率")
                    val bitrateKbps = params["INTENT_VIDEO_BITRATE"]?.toIntOrNull()
                        ?: return StepConversion(error = "录屏动作缺少有效码率")
                    val differenceThreshold = params["INTENT_EXCEPT_DIFF"]?.toDoubleOrNull()
                        ?: return StepConversion(error = "录屏动作缺少有效差异阈值")
                    if (dimensions.first !in 128..4096 || dimensions.second !in 128..4096 ||
                        dimensions.first % 2 != 0 || dimensions.second % 2 != 0 || frameRate !in 1..120 ||
                        bitrateKbps !in 100..50_000 || !differenceThreshold.isFinite() || differenceThreshold !in 0.1..100.0)
                        return StepConversion(error = "录屏参数超出当前执行器支持范围")
                    StepConversion(
                        listOf(
                            step(
                                "start_screen_recording",
                                mapOf(
                                    "name" to (params["title"]?.takeIf(String::isNotBlank)
                                        ?: "Legacy SoloPi response recording"),
                                    "output_width" to dimensions.first,
                                    "output_height" to dimensions.second,
                                    "frame_rate" to frameRate,
                                    "bitrate_kbps" to bitrateKbps,
                                    "difference_threshold_percent" to differenceThreshold,
                                    "wait_for_permission_seconds" to 60
                                )
                            )
                        )
                    )
                }
                "stopRecordScreen" -> StepConversion(
                    listOf(
                        step(
                            "stop_screen_recording",
                            mapOf("analyze_after_stop" to true, "legacy_require_analysis" to true)
                        )
                    )
                )
                else -> StepConversion(error = "扩展动作 '${params["targetAction"]}' 暂无等价执行器")
            }
            "LET", "LET_NODE" -> {
                val name = params["allocKey"] ?: return StepConversion(error = "变量动作缺少 allocKey")
                val value = params["allocValue"] ?: return StepConversion(error = "变量动作缺少 allocValue")
                val rawType = params["allocType"]
                if (rawType != null && rawType !in setOf("0", "1") && !rawType.contains("\${"))
                    return StepConversion(error = "变量动作类型无效")
                val type = if (rawType == "0") "integer" else "string"
                val assignment = mapOf("name" to name, "value" to value, "type" to type) +
                    (rawType?.takeIf { it.contains("\${") }?.let { mapOf("legacy_alloc_type" to it) } ?: emptyMap())
                if (action == "LET_NODE") {
                    val loc = clickLocator()
                    if (loc.isEmpty()) StepConversion(error = "节点变量动作没有可用定位信息") else StepConversion(
                        listOf(
                            step(
                                ReplayControlFlow.SET_NODE_VARIABLE,
                                assignment + mapOf("locator" to loc)
                            )
                        )
                    )
                } else {
                    StepConversion(listOf(step(ReplayControlFlow.SET_VARIABLE, assignment)))
                }
            }
            "LOAD_PARAM" -> params["appUrl"]
                ?.let { StepConversion(listOf(step(ReplayControlFlow.LOAD_VARIABLES, mapOf("url" to it)))) }
                ?: StepConversion(error = "远程参数动作缺少 appUrl")
            "CHECK", "CHECK_NODE" -> {
                val expression = params["check"] ?: return StepConversion(error = "$action 缺少 check 参数")
                val arguments = mutableMapOf<String, Any?>("expression" to expression)
                val dynamic = expression.contains("\${")
                val fixedAssertion = expression.startsWith("assert::") && !dynamic
                if (action == "CHECK_NODE" || fixedAssertion) {
                    val loc = clickLocator()
                    if (loc.isEmpty()) return StepConversion(error = "节点检查动作没有可用定位信息")
                    arguments["locator"] = loc
                } else if (dynamic) {
                    clickLocator().takeIf { it.isNotEmpty() }?.let { arguments["locator"] = it }
                }
                if (fixedAssertion) {
                    if (expression != "assert::assert") return StepConversion(error = "不支持的节点检查动作 '$expression'")
                    arguments["expected"] = params["assertInputContent"]
                        ?: return StepConversion(error = "节点检查缺少 assertInputContent")
                    arguments["mode"] = params["assertMode"] ?: "assert_contain"
                } else if (dynamic && params["assertInputContent"] != null) {
                    arguments["expected"] = params["assertInputContent"]
                    arguments["mode"] = params["assertMode"] ?: "assert_contain"
                }
                StepConversion(listOf(step(ReplayControlFlow.CHECK, arguments)))
            }
            "CHANGE_MODE" -> params["descriptorMode"]
                ?.takeIf { it == "accessibilityMode" || it == "captureMode" || it.contains("\${") }
                ?.let { StepConversion(listOf(step(ReplayControlFlow.CHANGE_MODE, mapOf("mode" to it)))) }
                ?: StepConversion(error = "切换定位模式缺少或不支持 descriptorMode")
            "IF", "WHILE" -> {
                val expression = params["check"] ?: return StepConversion(error = "$action 缺少 check 参数")
                val rawScope = params["scope"] ?: return StepConversion(error = "$action 缺少整数 scope 参数")
                val scope: Any = if (rawScope.contains("\${")) rawScope else rawScope.toIntOrNull()
                    ?: return StepConversion(error = "$action 缺少整数 scope 参数")
                val name = if (action == "IF") ReplayControlFlow.IF else ReplayControlFlow.WHILE
                StepConversion(
                    listOf(
                        step(
                            name,
                            buildMap {
                                put("expression", expression)
                                put("scope", scope)
                                clickLocator().takeIf { it.isNotEmpty() }?.let { put("locator", it) }
                                if (expression.startsWith("assert::") && !expression.contains("\${")) {
                                    if (expression != "assert::assert") {
                                        return StepConversion(error = "不支持的控制流节点检查 '$expression'")
                                    }
                                    put(
                                        "expected",
                                        params["assertInputContent"]
                                            ?: return StepConversion(error = "$action 节点检查缺少 assertInputContent")
                                    )
                                    put("mode", params["assertMode"] ?: "assert_contain")
                                } else if (expression.contains("\${") && params["assertInputContent"] != null) {
                                    put("expected", params["assertInputContent"])
                                    put("mode", params["assertMode"] ?: "assert_contain")
                                }
                            }
                        )
                    )
                )
            }
            "BREAK" -> StepConversion(listOf(step(ReplayControlFlow.BREAK)))
            "CONTINUE" -> StepConversion(listOf(step(ReplayControlFlow.CONTINUE)))
            "FINISH" -> StepConversion(listOf(step(ReplayControlFlow.FINISH)))
            else -> StepConversion(error = "动作 '$rawAction' 暂无等价执行器")
        }
    }

    private data class DecodedParams(val params: Map<String, String> = emptyMap(), val error: String? = null)

    private fun decodeParams(method: JsonObject, aesSeed: String): DecodedParams {
        val values = method.obj("operationParam") ?: return DecodedParams()
        val encrypted = method.get("encrypt")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        val params = linkedMapOf<String, String>()
        values.entrySet().forEach { (key, value) ->
            if (value.isJsonNull) return@forEach
            if (!value.isJsonPrimitive) return DecodedParams(error = "参数 '$key' 必须是字符串")
            val raw = value.asString
            if (encrypted && raw.isLegacyCiphertext()) {
                if (aesSeed.isEmpty()) return DecodedParams(error = "参数 '$key' 需要旧 SoloPi AES seed")
                val decoded = runCatching { LegacySoloPiCrypto.decrypt(raw, aesSeed) }.getOrElse {
                    return DecodedParams(error = "参数 '$key' 解密失败，请检查 SoloPi AES seed")
                }
                params[key] = decoded
            } else {
                params[key] = raw
            }
        }
        return DecodedParams(params)
    }

    private fun convertGesture(stepId: String, action: String, params: Map<String, String>, locator: Map<String, Any?>?): StepConversion {
        val path = params["gesturePath"]
            ?: return StepConversion(error = "手势动作缺少 gesturePath")
        if (path.contains("\${")) {
            val rawDuration = params["gestureFilter"] ?: return StepConversion(error = "手势动作缺少有效的 gestureFilter")
            if (!rawDuration.contains("\${") && rawDuration.toLongOrNull()?.let { it in 1..30_000 } != true)
                return StepConversion(error = "手势动作缺少有效的 gestureFilter")
            if (action != "GLOBAL_GESTURE" && locator.isNullOrEmpty()) return StepConversion(error = "节点手势缺少可用定位信息")
            val key = if (action == "GLOBAL_GESTURE") "legacy_screen_points" else "legacy_node_points"
            val base = if (action == "GLOBAL_GESTURE") emptyMap() else locator.orEmpty()
            return StepConversion(listOf(TestStep(stepId, "phone_gesture", base + mapOf(
                key to path, "legacy_dynamic_points" to true, "legacy_equal_segment_time" to true,
                "legacy_segment_duration_ms" to rawDuration
            ))))
        }
        if (!ImportJsonDepth.isAllowed(path)) return StepConversion(error = "gesturePath 嵌套过深或结构不完整")
        val points = runCatching { JsonParser.parseString(path).asJsonArray }.getOrElse {
            return StepConversion(error = "gesturePath 不是有效 JSON 数组")
        }
        val maxPoints = com.alipay.pi.service.accessibility.PhoneActionSupport.MAX_LEGACY_GESTURE_POINTS
        if (points.size() !in 2..maxPoints) return StepConversion(error = "gesturePath 必须包含 2-$maxPoints 个点")
        val normalized = points.mapIndexed { index, element ->
            if (!element.isJsonObject) return StepConversion(error = "gesturePath[$index] 不是对象")
            val x = element.asJsonObject.number("x")?.toDouble()
                ?: return StepConversion(error = "gesturePath[$index] 缺少 x")
            val y = element.asJsonObject.number("y")?.toDouble()
                ?: return StepConversion(error = "gesturePath[$index] 缺少 y")
            if (!x.isFinite() || !y.isFinite() || x !in 0.0..<1.0 || y !in 0.0..<1.0)
                return StepConversion(error = "gesturePath[$index] 超出屏幕范围")
            mapOf("x" to x, "y" to y)
        }
        val rawDuration = params["gestureFilter"] ?: return StepConversion(error = "手势动作缺少有效的 gestureFilter")
        val timing = if (rawDuration.contains("\${")) mapOf("legacy_segment_duration_ms" to rawDuration) else {
            val segmentDuration = rawDuration.toLongOrNull()
                ?: return StepConversion(error = "手势动作缺少有效的 gestureFilter")
            val duration = com.alipay.pi.service.accessibility.PhoneActionSupport.legacyGestureDuration(segmentDuration, points.size())
                ?: return StepConversion(error = "手势总时长超出支持范围")
            mapOf("duration_ms" to duration)
        }
        if (action == "GLOBAL_GESTURE") return StepConversion(listOf(TestStep(stepId, "phone_gesture",
            mapOf("legacy_screen_points" to normalized, "legacy_equal_segment_time" to true) + timing)))
        if (locator.isNullOrEmpty()) return StepConversion(error = "节点手势缺少可用定位信息")
        return StepConversion(listOf(TestStep(stepId, "phone_gesture", locator +
            mapOf("legacy_node_points" to normalized, "legacy_equal_segment_time" to true) + timing)))
    }

    private fun convertPinch(stepId: String, action: String): StepConversion {
        return StepConversion(
            listOf(
                TestStep(
                    stepId,
                    "phone_pinch",
                    mapOf(
                        "legacy_pinch_direction" to if (action == "GLOBAL_PINCH_IN") "in" else "out",
                        "duration_ms" to 600
                    )
                )
            )
        )
    }

    private fun legacyBarcodeFormat(value: String?): String? = when (value?.takeIf { it.isNotEmpty() } ?: "EAN-13") {
        "EAN-13", "EAN_13" -> "EAN_13"
        "EAN-8", "EAN_8" -> "EAN_8"
        "CODE 128", "CODE_128" -> "CODE_128"
        "CODE 39", "CODE_39" -> "CODE_39"
        "QR CODE", "QR_CODE" -> "QR_CODE"
        "PDF 417", "PDF_417" -> "PDF_417"
        "Datamatrix", "DATA_MATRIX" -> "DATA_MATRIX"
        else -> null
    }

    private fun parseAbsolutePoint(value: String?): Pair<Int, Int>? {
        val parts = value?.split(',')?.map { it.trim().toDoubleOrNull() } ?: return null
        if (parts.size != 2 || parts.any { it == null || !it.isFinite() || it <= 1.0 || it > Int.MAX_VALUE }) return null
        return parts[0]!!.toInt() to parts[1]!!.toInt()
    }

    private fun parseSize(value: String?): Pair<Int, Int>? {
        val parts = value?.split(',', 'x', 'X')?.mapNotNull { it.trim().toIntOrNull() } ?: return null
        return parts.takeIf { it.size == 2 && it.all { size -> size > 0 } }?.let { it[0] to it[1] }
    }

    private fun String.isLegacyCiphertext(): Boolean =
        length >= 32 && length % 32 == 0 && all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.number(key: String): Number? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asNumber

    private fun JsonObject.obj(key: String): JsonObject? =
        get(key)?.takeIf(JsonElement::isJsonObject)?.asJsonObject

    private val ACTION_NAMES: Map<String, String> = buildMap {
        listOf(
            "CANCEL" to "cancel", "CLICK" to "click", "LONG_CLICK" to "longClick",
            "INPUT" to "input", "MULTI_CLICK" to "multiClick", "CLICK_IF_EXISTS" to "clickIfExists",
            "CLICK_QUICK" to "clickQuick", "CLICK_AND_INPUT" to "clickAndInput",
            "INPUT_SEARCH" to "inputSearch", "SCROLL_TO_BOTTOM" to "scrollToBottom",
            "SCROLL_TO_TOP" to "scrollToTop", "SCROLL_TO_RIGHT" to "scrollToRight",
            "SCROLL_TO_LEFT" to "scrollToLeft", "GESTURE" to "gesture", "ASSERT" to "assert",
            "SLEEP_UNTIL" to "sleepUntil", "OTHER_NODE" to "otherNode", "BACK" to "back",
            "RELOAD" to "reload", "HANDLE_ALERT" to "handleAlert", "JUMP_TO_PAGE" to "jumpToPage",
            "CHANGE_MODE" to "changeMode", "GENERATE_QR_CODE" to "generateQrCode",
            "GENERATE_BAR_CODE" to "generateBarCode", "GLOBAL_SCROLL_TO_BOTTOM" to "globalScrollToBottom",
            "GLOBAL_SCROLL_TO_TOP" to "globalScrollToTop", "GLOBAL_SCROLL_TO_RIGHT" to "globalScrollToRight",
            "GLOBAL_SCROLL_TO_LEFT" to "globalScrollToLeft", "KEYBOARD_INPUT" to "keyboardInput",
            "INPUT_GLOBAL" to "inputGlobal", "GLOBAL_PINCH_OUT" to "globalPinchOut",
            "GLOBAL_PINCH_IN" to "globalPinchIn", "GLOBAL_GESTURE" to "globalGesture",
            "GOTO_INDEX" to "goToIndex", "CLEAR_DATA" to "clearData", "ASSERT_TOAST" to "assertToast",
            "KILL_PROCESS" to "killProcess", "SLEEP" to "sleep", "SCREENSHOT" to "screenshot",
            "HOME" to "home", "NOTIFICATION" to "notification", "RECENT_TASK" to "recentTask",
            "DEVICE_INFO" to "deviceInfo", "EXECUTE_SHELL" to "executeShell", "PAUSE" to "pause",
            "RESUME" to "resume", "OTHER_GLOBAL" to "otherGlobal", "FINISH" to "finish",
            "FOCUS" to "focus", "LET_NODE" to "letNode", "LET" to "let", "LOAD_PARAM" to "load",
            "CHECK_NODE" to "checkNode", "CHECK" to "check", "FORCE_STOP" to "forceStop",
            "NORMAL_EXIT" to "slaveExit", "HANDLE_PERMISSION_ALERT" to "permissionAlert",
            "HIDE_INPUT_METHOD" to "inputMethod", "WHILE" to "while", "IF" to "if",
            "CONTINUE" to "continue", "BREAK" to "break", "DELETE_CASE" to "deleteCase",
            "EXPORT_CASE" to "exportCase", "PLAY_MULTI_TIMES" to "playMultiTimes",
            "GEN_MULTI_PARAM" to "genMultiParam"
        ).forEach { (name, code) ->
            put(name, name)
            put(code, name)
            put(code.lowercase(), name)
        }
        put("clickByScreenshot", "CLICK_BY_SCREENSHOT")
        put("clickbyscreenshot", "CLICK_BY_SCREENSHOT")
        put("assertScreenshot", "ASSERT_SCREENSHOT")
        put("assertscreenshot", "ASSERT_SCREENSHOT")
    }

    private val NON_REPLAY_ACTIONS = mapOf(
        "CANCEL" to "取消仅关闭原操作菜单，不会写入可执行用例",
        "DELETE_CASE" to "请使用用例列表的删除能力",
        "EXPORT_CASE" to "请使用用例列表的 JSON 导出能力",
        "PLAY_MULTI_TIMES" to "请使用 UI 套件运行或 Host CLI run-plan",
        "GEN_MULTI_PARAM" to "请使用用例参数编辑器或 Host CLI --parameter-file",
        "PAUSE" to "多设备暂停由 Host run-plan-multi 编排",
        "RESUME" to "多设备恢复由 Host run-plan-multi 编排",
        "NORMAL_EXIT" to "从机退出由 Host run-plan-multi 管理"
    )

    private val MODE_NODE_ACTIONS = setOf(
        "CLICK", "CLICK_QUICK", "LONG_CLICK", "MULTI_CLICK", "CLICK_IF_EXISTS", "CLICK_AND_INPUT",
        "INPUT_SEARCH", "INPUT", "FOCUS", "GESTURE", "SCROLL_TO_BOTTOM", "SCROLL_TO_TOP",
        "SCROLL_TO_LEFT", "SCROLL_TO_RIGHT", "SLEEP_UNTIL", "ASSERT", "LET_NODE", "CHECK_NODE",
        "CHECK", "IF", "WHILE", "OTHER_NODE"
    )
}
