package com.alipay.pi.testing

import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.model.TestStep
import com.google.gson.JsonParser
import com.google.gson.JsonObject
import com.google.gson.JsonElement
import com.google.gson.Gson
import java.util.UUID

/** Upgrade only identifiable, unchanged imported steps in memory; never rewrite user data. */
internal object LegacyActionReplayUpgrade {
    private fun actionKind(action: String?): String? = when {
        action == "KEYBOARD_INPUT" || action?.equals("keyboardInput", ignoreCase = true) == true -> "keyboard"
        action == "HANDLE_PERMISSION_ALERT" || action?.equals("permissionAlert", ignoreCase = true) == true -> "permission"
        action == "HANDLE_ALERT" || action?.equals("handleAlert", ignoreCase = true) == true -> "alert"
        else -> null
    }

    private fun upgrade(step: TestStep, kind: String?): TestStep = when {
        kind == "keyboard" && step.toolName == "phone_input_text" && step.arguments.keys == setOf("text") ->
            step.copy(arguments = step.arguments + ("legacy_keyboard" to true))
        kind == "permission" && step.toolName == "phone_handle_alert" && step.arguments == mapOf("action" to "allow") ->
            step.copy(arguments = mapOf("legacy_permission" to true))
        kind == "alert" && step.toolName == "phone_handle_alert" && step.arguments == mapOf("action" to "confirm") ->
            step.copy(arguments = mapOf("legacy_alert" to true))
        kind == "hide_keyboard" && step.toolName == "phone_hide_keyboard" && step.arguments.isEmpty() ->
            step.copy(toolName = "phone_hide_keyboard_if_visible", arguments = mapOf("legacy_required" to true))
        else -> step
    }

    fun apply(case: TestCaseEntity, steps: List<TestStep>, aesSeed: String = LegacySoloPiCrypto.DEFAULT_SEED): List<TestStep> {
        val log = case.legacyOperationLog ?: return steps
        if (case.legacySnapshotFingerprint == null || case.legacySnapshotFingerprint != ReplayCaseFingerprint.of(case) ||
            !ImportJsonDepth.isAllowed(log)) return steps
        val reconstructed = matchGeneratedIds(case, steps, log, aesSeed)
        if (reconstructed != steps) return reconstructed
        val ids = runCatching {
            val source = JsonParser.parseString(log).asJsonObject.getAsJsonArray("steps") ?: return steps
            if (source.size() == 1 && steps.size == 1) {
                val item = source[0].asJsonObject
                val action = item.getAsJsonObject("operationMethod")?.get("actionEnum")?.asString
                val rawId = item.get("stepId")
                if (rawId != null && !rawId.isJsonNull && (!rawId.isJsonPrimitive || !rawId.asJsonPrimitive.isString)) return steps
                val id = rawId?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    ?.takeIf { it.isNotBlank() }
                val kind = actionKind(action)
                if (kind != null && (id == null || id == steps[0].id)) return@runCatching mapOf(steps[0].id to kind)
            }
            val allIds = mutableSetOf<String>()
            val actionIds = mutableMapOf<String, String>()
            source.forEach { element ->
                val item = element.asJsonObject
                val id = item.get("stepId")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    ?.takeIf { it.isNotBlank() } ?: return matchGeneratedIds(case, steps, log, aesSeed)
                if (!allIds.add(id)) return steps
                val action = item.getAsJsonObject("operationMethod")?.get("actionEnum")?.asString
                actionKind(action)?.let { actionIds[id] = it }
            }
            actionIds
        }.getOrElse { return steps }
        if (steps.map { it.id }.toSet().size != steps.size) return steps
        return steps.map { step -> upgrade(step, ids[step.id]) }
    }

    private fun matchGeneratedIds(case: TestCaseEntity, steps: List<TestStep>, log: String, aesSeed: String): List<TestStep> = runCatching {
        val metadata = case.legacySourceMetadataJson?.let { LegacySourceMetadata.parseStored(it) ?: return steps } ?: JsonObject()
        val source = JsonObject().apply {
            addProperty("caseName", case.name); addProperty("caseDesc", case.intent)
            case.targetPackage?.let { addProperty("targetAppPackage", it) }
            addProperty("operationLog", log)
            metadata.entrySet().forEach { (key, value) -> add(key, value.deepCopy()) }
        }
        val converted = SoloPiCaseConverter.convert(listOf(source), aesSeed).takeIf { it.isSuccess }?.cases?.singleOrNull() ?: return steps
        val configuredMode = runCatching {
            JsonParser.parseString(metadata.get("advanceSettings").asString).asJsonObject.get("descriptorMode")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.trim()
        }.getOrNull()?.takeIf { it in setOf("accessibilityMode", "captureMode") }
        val missingSetup = converted.steps.size == steps.size + 1 && converted.steps.firstOrNull()?.let {
            configuredMode != null && it.toolName == ReplayControlFlow.CHANGE_MODE &&
                it.arguments["mode"] == configuredMode && it.id in converted.generatedStepIds
        } == true
        val expectedSteps = if (missingSetup) converted.steps.drop(1) else converted.steps
        if (expectedSteps.size != steps.size) return steps
        val sourceSteps = JsonParser.parseString(log).asJsonObject.getAsJsonArray("steps")
        if (sourceSteps.any { element ->
                val id = element.asJsonObject.get("stepId")
                id != null && !id.isJsonNull && (!id.isJsonPrimitive || !id.asJsonPrimitive.isString)
            }) return steps
        val explicit = sourceSteps.mapNotNull {
            it.asJsonObject.get("stepId")?.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isString }
                ?.asString?.takeIf(String::isNotBlank)
        }
        val roots = mutableMapOf<String, String>()
        val upgrades = mutableMapOf<Int, String>()
        val restoredFields = mutableSetOf<Int>()
        val restoredEditorActions = mutableSetOf<Int>()
        val restoredGalleryActions = mutableSetOf<Int>()
        val restoredScreenshotActions = mutableSetOf<Int>()
        val restoredEmptyInput = mutableSetOf<Int>()
        val restoredInputGroup = mutableSetOf<Int>()
        val restoredSamplingPolicy = mutableSetOf<Int>()
        val restoredGlobalInput = mutableSetOf<Int>()
        val restoredRequiredInput = mutableSetOf<Int>()
        val restoredModeFields = mutableMapOf<Int, Set<String>>()
        val gson = Gson()
        fun removeLostEmptyFields(expected: JsonElement, actual: JsonElement): Boolean {
            if (!expected.isJsonObject || !actual.isJsonObject) return false
            val left = expected.asJsonObject; val right = actual.asJsonObject
            var removed = false
            if (left.get("legacy_node")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true) {
                if (left.get("legacy_accessibility_node")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && !it.asBoolean } == true &&
                    !right.has("legacy_accessibility_node")) {
                    left.remove("legacy_accessibility_node"); removed = true
                }
                for (key in listOf("text", "desc", "resource_id")) {
                    if (left.get(key)?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isEmpty() } == true && !right.has(key)) {
                        left.remove(key); removed = true
                    }
                }
            }
            left.entrySet().forEach { (key, value) ->
                val other = right.get(key)
                if (other != null && removeLostEmptyFields(value, other)) removed = true
            }
            return removed
        }
        expectedSteps.forEachIndexed { index, expected ->
            val original = steps[index]
            val marker = original.arguments["legacy_initial_mode"]
            if (missingSetup && index == 0 && marker != null && marker != converted.steps.first().arguments["mode"]) return steps
            val actual = if (missingSetup && index == 0 && marker != null)
                original.copy(arguments = original.arguments - "legacy_initial_mode") else original
            val matchingRoots = converted.generatedStepIds.filter { expected.id == it || expected.id.startsWith("$it-") }
            if (matchingRoots.size > 1) return steps
            val root = matchingRoots.singleOrNull()
            if (root == null) {
                if (expected.id != actual.id) return steps
            } else {
                if (explicit.any { expected.id == it || expected.id.startsWith("$it-") }) return steps
                val suffix = expected.id.substring(root.length)
                if (!actual.id.endsWith(suffix) || actual.id.length != 36 + suffix.length) return steps
                val mapped = actual.id.take(36)
                if (runCatching { UUID.fromString(mapped).toString() }.getOrNull() != mapped ||
                    explicit.any { it == mapped || it.startsWith("$mapped-") || mapped.startsWith("$it-") } ||
                    roots[root]?.let { it != mapped } == true || roots.any { it.key != root && it.value == mapped }) return steps
                roots[root] = mapped
            }
            val oldKeyboard = expected.toolName == "phone_input_text" && expected.arguments["legacy_keyboard"] == true &&
                actual.toolName == expected.toolName && actual.arguments.keys == setOf("text")
            val oldPermission = expected.toolName == "phone_handle_alert" && expected.arguments == mapOf("legacy_permission" to true) &&
                actual.toolName == expected.toolName && actual.arguments == mapOf("action" to "allow")
            val oldAlert = expected.toolName == "phone_handle_alert" && expected.arguments == mapOf("legacy_alert" to true) &&
                actual.toolName == expected.toolName && actual.arguments == mapOf("action" to "confirm")
            val oldHideKeyboard = expected.toolName == "phone_hide_keyboard_if_visible" && expected.arguments == mapOf("legacy_required" to true) &&
                actual.toolName == "phone_hide_keyboard" && actual.arguments.isEmpty()
            val oldEditorAction = expected.toolName == "phone_press_enter" &&
                expected.arguments["legacy_editor_text"] is String && actual.toolName == expected.toolName &&
                !actual.arguments.containsKey("legacy_editor_text")
            val oldGalleryAction = expected.toolName == "phone_generate_barcode" &&
                expected.arguments["legacy_publish_gallery"] == true && actual.toolName == expected.toolName &&
                !actual.arguments.containsKey("legacy_publish_gallery")
            val oldScreenshotAction = expected.toolName == "phone_screenshot" &&
                expected.arguments["legacy_screenshot_name"] is String && actual.toolName == expected.toolName &&
                !actual.arguments.containsKey("legacy_screenshot_name")
            val comparable = when {
                oldKeyboard -> expected.copy(id = actual.id, arguments = expected.arguments - "legacy_keyboard")
                oldPermission -> expected.copy(id = actual.id, arguments = mapOf("action" to "allow"))
                oldAlert -> expected.copy(id = actual.id, arguments = mapOf("action" to "confirm"))
                oldHideKeyboard -> expected.copy(id = actual.id, toolName = "phone_hide_keyboard", arguments = emptyMap())
                oldEditorAction -> expected.copy(id = actual.id, arguments = expected.arguments - "legacy_editor_text")
                oldGalleryAction -> expected.copy(id = actual.id, arguments = expected.arguments - "legacy_publish_gallery")
                oldScreenshotAction -> expected.copy(id = actual.id, arguments = expected.arguments - "legacy_screenshot_name")
                else -> expected.copy(id = actual.id)
            }
            val comparableJson: JsonElement = gson.toJsonTree(comparable)
            val actualJson: JsonElement = gson.toJsonTree(actual)
            val restoredField = removeLostEmptyFields(comparableJson, actualJson)
            val expectedArgs = comparableJson.asJsonObject.getAsJsonObject("arguments")
            val actualArgs = actualJson.asJsonObject.getAsJsonObject("arguments")
            val emptyInputFields = setOf("legacy_empty_input_text", "legacy_empty_input_span")
            val missingEmptyInput = emptyInputFields.all { expectedArgs?.has(it) == true && actualArgs?.has(it) != true }
            if (missingEmptyInput) emptyInputFields.forEach { expectedArgs.remove(it) }
            val missingInputGroup = expectedArgs?.has("legacy_input_group_span") == true && actualArgs?.has("legacy_input_group_span") != true
            if (missingInputGroup) expectedArgs.remove("legacy_input_group_span")
            val missingRequiredInput = expectedArgs?.has("legacy_required_input_text") == true && actualArgs?.has("legacy_required_input_text") != true
            if (missingRequiredInput) expectedArgs.remove("legacy_required_input_text")
            val missingSamplingPolicy = expected.toolName == "start_performance_session" &&
                expectedArgs?.get("sampling_policy")?.asString == "legacy_per_metric" && actualArgs?.has("sampling_policy") != true
            if (missingSamplingPolicy) expectedArgs.remove("sampling_policy")
            val missingGlobalInput = expected.toolName == "phone_legacy_replace_text" &&
                expectedArgs?.get("legacy_global_input")?.asBoolean == true && actualArgs?.has("legacy_global_input") != true
            if (missingGlobalInput) expectedArgs.remove("legacy_global_input")
            val modeFields = listOf("legacy_node_mode", "legacy_node_missing", "legacy_initial_mode").filter { key ->
                expectedArgs?.has(key) == true && actualArgs?.has(key) != true
            }.toSet()
            modeFields.forEach { expectedArgs.remove(it) }
            if (comparableJson != actualJson) return steps
            if (restoredField) restoredFields.add(index)
            if (modeFields.isNotEmpty()) restoredModeFields[index] = modeFields
            if (oldKeyboard) upgrades[index] = "keyboard"
            if (oldPermission) upgrades[index] = "permission"
            if (oldAlert) upgrades[index] = "alert"
            if (oldHideKeyboard) upgrades[index] = "hide_keyboard"
            if (oldEditorAction) restoredEditorActions.add(index)
            if (oldGalleryAction) restoredGalleryActions.add(index)
            if (oldScreenshotAction) restoredScreenshotActions.add(index)
            if (missingEmptyInput) restoredEmptyInput.add(index)
            if (missingInputGroup) restoredInputGroup.add(index)
            if (missingRequiredInput) restoredRequiredInput.add(index)
            if (missingSamplingPolicy) restoredSamplingPolicy.add(index)
            if (missingGlobalInput) restoredGlobalInput.add(index)
        }
        val upgradedSteps = steps.mapIndexed { index, original ->
            val step = if (missingSetup && index == 0) original.copy(arguments = original.arguments - "legacy_initial_mode") else original
            if (index in restoredFields) expectedSteps[index].copy(id = step.id)
            else {
                val upgraded = upgrade(step, upgrades[index])
                val fields = restoredModeFields[index].orEmpty()
                val restored = (if (index in restoredEditorActions) setOf("legacy_editor_text") else emptySet()) +
                    (if (index in restoredGalleryActions) setOf("legacy_publish_gallery") else emptySet()) +
                    (if (index in restoredScreenshotActions) setOf("legacy_screenshot_name") else emptySet()) +
                    (if (index in restoredEmptyInput) setOf("legacy_empty_input_text", "legacy_empty_input_span") else emptySet()) +
                    (if (index in restoredInputGroup) setOf("legacy_input_group_span") else emptySet()) +
                    (if (index in restoredRequiredInput) setOf("legacy_required_input_text") else emptySet()) +
                    (if (index in restoredSamplingPolicy) setOf("sampling_policy") else emptySet()) +
                    (if (index in restoredGlobalInput) setOf("legacy_global_input") else emptySet())
                upgraded.copy(arguments = upgraded.arguments + expectedSteps[index].arguments.filterKeys { it in fields || it in restored })
            }
        }
        if (missingSetup) listOf(converted.steps.first()) + upgradedSteps else upgradedSteps
    }.getOrElse { steps }
}
