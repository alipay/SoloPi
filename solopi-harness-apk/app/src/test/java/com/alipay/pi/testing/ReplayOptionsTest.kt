package com.alipay.pi.testing

import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.TestAssertion
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayOptionsTest {
    @Test fun duplicateSourceIdsRestoreOnlyAfterFullOrderedMatch() {
        val log = """{"steps":[{"stepId":"same","operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false,"operationParam":{"text":"a1b"}}},{"stepId":"same","operationMethod":{"actionEnum":"HANDLE_ALERT","encrypt":false}},{"operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { step -> when (step.toolName) {
            "phone_input_text" -> step.copy(arguments = step.arguments - "legacy_keyboard")
            "phone_handle_alert" -> step.copy(arguments = mapOf("action" to "confirm"))
            else -> step
        } }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val result = LegacyActionReplayUpgrade.apply(saved, old)
        assertEquals(true, result.first().arguments["legacy_keyboard"])
        assertEquals(true, result[1].arguments["legacy_alert"])
        assertEquals(old.map { it.id }, result.map { it.id })
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
        val changed = old.toMutableList().apply { this[0] = this[0].copy(arguments = this[0].arguments + ("text" to "changed")) }
        val changedRaw = raw.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(changedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedRaw)), changed))
        val reordered = listOf(old[1], old[0], old[2])
        val reorderedRaw = raw.copy(stepsJson = Gson().toJson(reordered))
        assertEquals(reordered, LegacyActionReplayUpgrade.apply(reorderedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(reorderedRaw)), reordered))
    }
    @Test fun generatedIdsRestorePerformanceAndLocatorFieldsTogether() {
        val log = """{"steps":[{"operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecord","checkList":"CPU,Memory"}}},{"operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}"""
        val source = com.google.gson.JsonObject().apply {
            addProperty("caseName", "case"); addProperty("caseDesc", "check")
            addProperty("targetAppPackage", "com.example.target"); addProperty("operationLog", log)
        }
        val converted = SoloPiCaseConverter.convert(listOf(source))
        assertTrue(converted.error, converted.isSuccess)
        val old = converted.cases.single().steps.map { step ->
            step.copy(arguments = step.arguments - "sampling_policy" - "legacy_node_mode" - "legacy_node_missing")
        }
        val raw = case.copy(targetPackage = "com.example.target", stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val restored = LegacyActionReplayUpgrade.apply(saved, old)
        assertEquals("legacy_per_metric", restored.first().arguments["sampling_policy"])
        assertEquals("accessibilityMode", restored.last().arguments["legacy_node_mode"])
        assertEquals(old.map { it.id }, restored.map { it.id })
        val changed = old.map { if (it.toolName == "start_performance_session") it.copy(arguments = it.arguments + ("sampling_policy" to "snapshot")) else it }
        val changedCase = raw.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(changedCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedCase)), changed))
    }
    @Test fun oldPerformanceSnapshotRestoresSamplingPolicyOnlyWhenUnchanged() {
        val log = """{"steps":[{"stepId":"perf","operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecord","checkList":"CPU,Memory"}}}]}"""
        val source = com.google.gson.JsonObject().apply {
            addProperty("caseName", "case"); addProperty("caseDesc", "check")
            addProperty("targetAppPackage", "com.example.target"); addProperty("operationLog", log)
        }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { it.copy(arguments = it.arguments - "sampling_policy") }
        val raw = case.copy(targetPackage = "com.example.target", stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        assertEquals("legacy_per_metric", LegacyActionReplayUpgrade.apply(saved, old).single().arguments["sampling_policy"])
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
        val changed = old.map { it.copy(arguments = it.arguments + ("items" to "Battery")) }
        val altered = raw.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(altered.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(altered)), changed))
    }
    private val case = TestCaseEntity(id = "case-1", name = "case", intent = "check", targetPackage = "com.example.app")

    @Test fun oldKeyboardHideIsRestoredOnlyWhenWholeSnapshotMatches() {
        for (stepId in listOf("\"stepId\":\"hide\",", "")) {
            val log = """{"steps":[{$stepId"operationMethod":{"actionEnum":"HIDE_INPUT_METHOD","encrypt":false}},{"stepId":"back","operationMethod":{"actionEnum":"BACK","encrypt":false}}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log)
            }
            val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
            val old = converted.map { if (it.toolName == "phone_hide_keyboard_if_visible")
                it.copy(toolName = "phone_hide_keyboard", arguments = emptyMap()) else it }
            val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
            val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
            val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
            assertEquals("phone_hide_keyboard_if_visible", upgraded.first().toolName)
            assertEquals(true, upgraded.first().arguments["legacy_required"])
            assertEquals(old.map { it.id }, upgraded.map { it.id })
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
            val changed = old.map { if (it.toolName == "phone_press_back") it.copy(toolName = "phone_press_home") else it }
            val changedCase = raw.copy(stepsJson = Gson().toJson(changed))
            assertEquals(changed, LegacyActionReplayUpgrade.apply(changedCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedCase)), changed))
        }
    }

    @Test fun oldSearchInputRestoresGroupOnlyForMatchingSnapshot() {
        val log = """{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"hello"}},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { it.copy(arguments = it.arguments - "legacy_input_group_span") }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        assertEquals(4, LegacyActionReplayUpgrade.apply(saved, old).first().arguments["legacy_input_group_span"])
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
        val changed = old.toMutableList().apply { this[1] = this[1].copy(arguments = mapOf("text" to "changed")) }
        val changedRaw = raw.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(changedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedRaw)), changed))
    }

    @Test fun oldClickInputRestoresGuardOnlyForMatchingSnapshot() {
        for (id in listOf("\"stepId\":\"input\",", "")) {
            val log = """{"steps":[{$id"operationMethod":{"actionEnum":"CLICK_AND_INPUT","encrypt":false,"operationParam":{"text":"${'$'}{value}"}},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log)
            }
            val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
            val old = converted.map { it.copy(arguments = it.arguments - "legacy_empty_input_text" - "legacy_empty_input_span") }
            val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
            val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
            val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
            assertEquals("${'$'}{value}", upgraded.first().arguments["legacy_empty_input_text"])
            assertEquals(3, upgraded.first().arguments["legacy_empty_input_span"])
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(legacyOperationLog = null), old))
            val changed = old.toMutableList().apply { this[1] = this[1].copy(arguments = mapOf("text" to "other")) }
            val changedRaw = raw.copy(stepsJson = Gson().toJson(changed))
            assertEquals(changed, LegacyActionReplayUpgrade.apply(changedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedRaw)), changed))
        }
    }

    @Test fun oldScreenshotNameIsRestoredOnlyForMatchingSnapshot() {
        for (id in listOf("\"stepId\":\"shot\",", "")) {
            val log = """{"steps":[{$id"operationMethod":{"actionEnum":"SCREENSHOT","encrypt":false,"operationParam":{"text":"${'$'}{name}"}}}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log)
            }
            val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
            val old = converted.map { it.copy(arguments = it.arguments - "legacy_screenshot_name") }
            val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
            val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
            assertEquals("${'$'}{name}", LegacyActionReplayUpgrade.apply(saved, old).single().arguments["legacy_screenshot_name"])
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(legacyOperationLog = null), old))
        }
    }

    @Test fun oldGeneratedCodeRestoresGalleryOnlyForMatchingSnapshot() {
        for (id in listOf("\"stepId\":\"code\",", "")) {
            val log = """{"steps":[{$id"operationMethod":{"actionEnum":"GENERATE_QR_CODE","encrypt":false,"operationParam":{"scheme":"fixture"}}}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log)
            }
            val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
            val old = converted.map { it.copy(arguments = it.arguments - "legacy_publish_gallery") }
            val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
            val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
            assertEquals(true, LegacyActionReplayUpgrade.apply(saved, old).single().arguments["legacy_publish_gallery"])
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
            val changed = old.map { it.copy(arguments = it.arguments + ("content" to "changed")) }
            val changedRaw = raw.copy(stepsJson = Gson().toJson(changed))
            assertEquals(changed, LegacyActionReplayUpgrade.apply(changedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedRaw)), changed))
        }
    }

    @Test fun oldNonAccessibilityNodeTypeIsRestoredOnlyForAnUnchangedSnapshot() {
        for (nodeType in listOf("", "\"nodeType\":\"\",", "\"nodeType\":\"OtherNode\",")) {
            val node = """{$nodeType"className":"android.widget.TextView","text":"target"}"""
            val log = """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":$node},{"stepId":"condition","operationMethod":{"actionEnum":"IF","encrypt":false,"operationParam":{"check":"${'$'}{node.text}=target","scope":"0"}},"operationNode":$node}]}"""
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log)
            }
            val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
            val old = converted.map { step ->
                val locator = step.arguments["locator"] as? Map<*, *>
                if (locator != null) step.copy(arguments = step.arguments + ("locator" to (locator - "legacy_accessibility_node")))
                else step.copy(arguments = step.arguments - "legacy_accessibility_node")
            }
            val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
            val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
            val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
            assertEquals(false, upgraded.first().arguments["legacy_accessibility_node"])
            assertEquals(false, (upgraded.last().arguments["locator"] as Map<*, *>)["legacy_accessibility_node"])
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
            assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(legacyOperationLog = null), old))
            val conflict = old.toMutableList().apply { this[0] = this[0].copy(arguments = this[0].arguments + ("legacy_accessibility_node" to true)) }
            val conflictCase = raw.copy(stepsJson = Gson().toJson(conflict))
            assertEquals(conflict, LegacyActionReplayUpgrade.apply(conflictCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(conflictCase)), conflict))
        }
    }

    @Test fun oldSearchSubmissionRestoresOnlyFromAnUnchangedCompleteSnapshot() {
        for (id in listOf("\"stepId\":\"search\",", "")) {
            for (text in listOf("query", "${'$'}{query}")) {
                val log = """{"steps":[{$id"operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"$text"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","description":"search"}}]}"""
                val source = com.google.gson.JsonObject().apply {
                    addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log)
                }
                val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
                val old = converted.map { if (it.toolName == "phone_press_enter") it.copy(arguments = it.arguments - "legacy_editor_text") else it }
                val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
                val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
                val result = LegacyActionReplayUpgrade.apply(saved, old)
                assertEquals(text, result.single { it.toolName == "phone_press_enter" }.arguments["legacy_editor_text"])
                assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
                assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(legacyOperationLog = null), old))
                val changed = old.map { if (it.toolName == "phone_legacy_replace_text") it.copy(arguments = it.arguments + ("text" to "changed")) else it }
                val changedCase = raw.copy(stepsJson = Gson().toJson(changed))
                assertEquals(changed, LegacyActionReplayUpgrade.apply(changedCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedCase)), changed))
                val duplicate = old.mapIndexed { index, step -> if (index == 1) step.copy(id = old[0].id) else step }
                val duplicateCase = raw.copy(stepsJson = Gson().toJson(duplicate))
                assertEquals(duplicate, LegacyActionReplayUpgrade.apply(duplicateCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(duplicateCase)), duplicate))
            }
        }
    }

    @Test fun unchangedLegacySnapshotRestoresInitialMode() {
        val log = """{"steps":[{"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"10"}}}]}"""
        val settings = """{"descriptorMode":"captureMode"}"""
        val source = com.google.gson.JsonObject().apply {
            addProperty("caseName", "case"); addProperty("caseDesc", "check")
            addProperty("operationLog", log); addProperty("advanceSettings", settings)
        }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.drop(1)
        val metadata = requireNotNull(LegacySourceMetadata.fromImport(source)).toString()
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log, legacySourceMetadataJson = metadata)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
        assertEquals(ReplayControlFlow.CHANGE_MODE, upgraded.first().toolName)
        assertEquals("captureMode", upgraded.first().arguments["mode"])
        assertEquals(old, upgraded.drop(1))
        val marked = old.mapIndexed { index, step -> if (index == 0) step.copy(arguments = step.arguments + ("legacy_initial_mode" to "captureMode")) else step }
        val markedRaw = raw.copy(stepsJson = Gson().toJson(marked))
        val restored = LegacyActionReplayUpgrade.apply(markedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(markedRaw)), marked)
        assertEquals("captureMode", restored.first().arguments["mode"])
        assertEquals(old, restored.drop(1))
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
    }

    @Test fun storedLegacyLocatorModesRequireAnUnchangedCompleteConversion() {
        val log = """{"steps":[{"stepId":"mode","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"captureMode"}}},{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same"}},{"stepId":"optional","operationMethod":{"actionEnum":"CLICK_IF_EXISTS","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same"}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { it.copy(arguments = it.arguments - "legacy_node_mode" - "legacy_node_missing") }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
        assertEquals("accessibilityMode", upgraded[1].arguments["legacy_node_mode"])
        assertEquals("required", upgraded[1].arguments["legacy_node_missing"])
        assertEquals("optional", upgraded[2].arguments["legacy_node_missing"])
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(legacyOperationLog = null), old))
        val changed = old.toMutableList().apply { this[1] = this[1].copy(arguments = this[1].arguments + ("text" to "changed")) }
        val changedRaw = saved.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(changedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedRaw)), changed))
        val conflict = old.toMutableList().apply { this[1] = this[1].copy(arguments = this[1].arguments + ("legacy_node_mode" to "captureMode")) }
        val conflictRaw = saved.copy(stepsJson = Gson().toJson(conflict))
        assertEquals(conflict, LegacyActionReplayUpgrade.apply(conflictRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(conflictRaw)), conflict))
    }

    @Test fun restoredEmptyResourceIdRequiresFullUnchangedConversion() {
        val log = """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same","resourceId":""}},{"operationMethod":{"actionEnum":"HANDLE_ALERT","encrypt":false}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { step -> when (step.toolName) {
            "phone_click_element_at" -> step.copy(arguments = step.arguments - "resource_id")
            "phone_handle_alert" -> step.copy(arguments = mapOf("action" to "confirm"))
            else -> step
        } }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
        assertEquals("", upgraded.first().arguments["resource_id"])
        assertEquals(true, upgraded.last().arguments["legacy_alert"])
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
        val different = old.toMutableList().apply { this[0] = this[0].copy(arguments = this[0].arguments + ("text" to "changed")) }
        val altered = saved.copy(stepsJson = Gson().toJson(different))
        assertEquals(different, LegacyActionReplayUpgrade.apply(altered.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(altered)), different))
        val present = old.toMutableList().apply { this[0] = this[0].copy(arguments = this[0].arguments + ("resource_id" to "other")) }
        val presentCase = saved.copy(stepsJson = Gson().toJson(present))
        assertEquals(present, LegacyActionReplayUpgrade.apply(presentCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(presentCase)), present))
    }

    @Test fun restoresMultipleEmptyLocatorFieldsWithoutOverwritingEdits() {
        val log = """{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"","description":"target","resourceId":""}},{"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { if (it.toolName == "phone_click_element_at") it.copy(arguments = it.arguments - "text" - "resource_id") else it }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
        assertEquals("", upgraded.first().arguments["text"])
        assertEquals("", upgraded.first().arguments["resource_id"])
        assertEquals("target", upgraded.first().arguments["desc"])
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(intent = "edited"), old))
        val modified = old.toMutableList().apply { this[0] = this[0].copy(arguments = this[0].arguments + ("text" to "changed")) }
        val modifiedRaw = saved.copy(stepsJson = Gson().toJson(modified))
        assertEquals(modified, LegacyActionReplayUpgrade.apply(modifiedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(modifiedRaw)), modified))
    }

    @Test fun restoresEmptyResourceIdInLegacyConditionLocator() {
        val log = """{"steps":[{"stepId":"check","operationMethod":{"actionEnum":"IF","encrypt":false,"operationParam":{"check":"${'$'}{node.text}=same","scope":"0"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same","description":"","resourceId":""}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source))
        assertEquals(null, converted.error)
        val steps = converted.cases.single().steps.map { step ->
            val locator = step.arguments["locator"] as Map<*, *>
            step.copy(arguments = step.arguments + ("locator" to (locator - "resource_id" - "desc")))
        }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(steps), legacyOperationLog = log)
        val updated = LegacyActionReplayUpgrade.apply(raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw)), steps)
        assertEquals("", (updated.single().arguments["locator"] as Map<*, *>)["resource_id"])
        assertEquals("", (updated.single().arguments["locator"] as Map<*, *>)["desc"])
    }

    @Test fun oldAlertStepsUpgradeOnlyWhenSourceAndSnapshotMatch() {
        val log = """{"steps":[{"operationMethod":{"actionEnum":"HANDLE_ALERT","encrypt":false}},{"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val steps = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
            if (it.toolName == "phone_handle_alert") it.copy(arguments = mapOf("action" to "confirm")) else it
        }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(steps), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        assertEquals(true, LegacyActionReplayUpgrade.apply(saved, steps).first().arguments["legacy_alert"])
        assertEquals(steps, LegacyActionReplayUpgrade.apply(saved.copy(intent = "edited"), steps))
        val changed = steps.toMutableList().apply { this[1] = this[1].copy(toolName = "phone_home") }
        val changedRaw = saved.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(changedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changedRaw)), changed))
        val singleLog = """{"steps":[{"operationMethod":{"actionEnum":"handleAlert"}}]}"""
        val single = listOf(TestStep(id = "generated", toolName = "phone_handle_alert", arguments = mapOf("action" to "confirm")))
        val singleRaw = case.copy(stepsJson = Gson().toJson(single), legacyOperationLog = singleLog)
        assertEquals(true, LegacyActionReplayUpgrade.apply(singleRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(singleRaw)), single).single().arguments["legacy_alert"])
    }

    @Test fun oldPermissionStepsUpgradeOnlyForMatchingUneditedSnapshots() {
        val log = """{"steps":[{"stepId":"permission","operationMethod":{"actionEnum":"HANDLE_PERMISSION_ALERT","encrypt":false}},{"operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { if (it.toolName == "phone_handle_alert") it.copy(arguments = mapOf("action" to "allow")) else it }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        assertEquals(true, LegacyActionReplayUpgrade.apply(saved, old).first().arguments["legacy_permission"])
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), old))
        val altered = old.toMutableList().apply { this[1] = this[1].copy(toolName = "phone_home") }
        val alteredCase = saved.copy(stepsJson = Gson().toJson(altered))
        assertEquals(altered, LegacyActionReplayUpgrade.apply(alteredCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(alteredCase)), altered))
        val singleLog = """{"steps":[{"operationMethod":{"actionEnum":"permissionAlert"}}]}"""
        val single = listOf(TestStep(id = "generated", toolName = "phone_handle_alert", arguments = mapOf("action" to "allow")))
        val singleRaw = case.copy(stepsJson = Gson().toJson(single), legacyOperationLog = singleLog)
        assertEquals(true, LegacyActionReplayUpgrade.apply(singleRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(singleRaw)), single).single().arguments["legacy_permission"])
        val explicitLog = """{"steps":[{"stepId":"p","operationMethod":{"actionEnum":"HANDLE_PERMISSION_ALERT"}},{"stepId":"other","operationMethod":{"actionEnum":"HANDLE_ALERT"}}]}"""
        val explicit = listOf(single.single().copy(id = "p"), single.single().copy(id = "other"))
        val explicitRaw = case.copy(stepsJson = Gson().toJson(explicit), legacyOperationLog = explicitLog)
        val explicitResult = LegacyActionReplayUpgrade.apply(explicitRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(explicitRaw)), explicit)
        assertEquals(true, explicitResult[0].arguments["legacy_permission"])
        assertEquals(explicit[1], explicitResult[1])
    }

    @Test
    fun unchangedLegacyKeyboardStepsUpgradeWithoutChangingStoredData() {
        val steps = listOf(TestStep(id = "key", toolName = "phone_input_text", arguments = mapOf("text" to "a1b")),
            TestStep(id = "other", toolName = "phone_input_text", arguments = mapOf("text" to "ordinary")))
        val log = """{"steps":[{"stepId":"key","operationMethod":{"actionEnum":"keyboardInput"}},{"stepId":"other","operationMethod":{"actionEnum":"INPUT_GLOBAL"}}]}"""
        val raw = case.copy(stepsJson = Gson().toJson(steps), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val upgraded = LegacyActionReplayUpgrade.apply(saved, steps)
        assertEquals(true, upgraded[0].arguments["legacy_keyboard"])
        assertEquals(steps[1], upgraded[1])
        assertEquals(mapOf("text" to "a1b"), steps[0].arguments)
        assertEquals(steps, LegacyActionReplayUpgrade.apply(saved.copy(name = "edited"), steps))
        assertEquals(steps, LegacyActionReplayUpgrade.apply(saved.copy(legacyOperationLog = log.replace("other", "key")), steps))
        assertEquals(steps, LegacyActionReplayUpgrade.apply(saved.copy(legacyOperationLog = log.replace("\"stepId\":\"key\",", "")), steps))
        assertEquals(steps + steps[0], LegacyActionReplayUpgrade.apply(saved, steps + steps[0]))
        val single = listOf(steps[0].copy(id = "generated-id"))
        val noIdLog = """{"steps":[{"operationMethod":{"actionEnum":"KEYBOARD_INPUT"}}]}"""
        val noId = case.copy(stepsJson = Gson().toJson(single), legacyOperationLog = noIdLog)
        val noIdSaved = noId.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(noId))
        assertEquals(true, LegacyActionReplayUpgrade.apply(noIdSaved, single).single().arguments["legacy_keyboard"])
        val differentId = noIdSaved.copy(legacyOperationLog = noIdLog.replace("\"operationMethod\"", "\"stepId\":\"other\",\"operationMethod\""))
        assertEquals(single, LegacyActionReplayUpgrade.apply(differentId, single))
    }

    @Test
    fun legacyGlobalInputMarkerRequiresCompleteMatchingConversion() {
        val log = """{"steps":[{"operationMethod":{"actionEnum":"INPUT_GLOBAL","encrypt":false,"operationParam":{"text":""}}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
            it.copy(arguments = it.arguments - "legacy_global_input")
        }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log,
            legacySourceMetadataJson = requireNotNull(LegacySourceMetadata.fromImport(source)).toString())
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        assertEquals(true, LegacyActionReplayUpgrade.apply(saved, old).single().arguments["legacy_global_input"])
        val changed = old.map { it.copy(arguments = it.arguments + ("text" to "changed")) }
        val edited = saved.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(edited.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(edited)), changed))
    }

    @Test
    fun legacyCaptureInputGuardRequiresCompleteMatchingConversion() {
        val log = """{"steps":[{"operationMethod":{"actionEnum":"INPUT","encrypt":false,"operationParam":{"text":""}},"operationNode":{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
            it.copy(arguments = it.arguments - "legacy_required_input_text")
        }
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log,
            legacySourceMetadataJson = requireNotNull(LegacySourceMetadata.fromImport(source)).toString())
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        assertEquals("", LegacyActionReplayUpgrade.apply(saved, old).first().arguments["legacy_required_input_text"])
        val changed = old.mapIndexed { index, step -> if (index == 1) step.copy(arguments = step.arguments + ("text" to "changed")) else step }
        val edited = saved.copy(stepsJson = Gson().toJson(changed))
        assertEquals(changed, LegacyActionReplayUpgrade.apply(edited.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(edited)), changed))
    }

    @Test
    fun generatedIdsRequireACompleteMatchingConversion() {
        val log = """{"steps":[{"operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false,"operationParam":{"text":"a1"}}},{"stepId":"pause","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val old = converted.map { if (it.toolName == "phone_input_text") it.copy(arguments = it.arguments - "legacy_keyboard") else it }
        val metadata = requireNotNull(LegacySourceMetadata.fromImport(source)).toString()
        val raw = case.copy(targetPackage = null, stepsJson = Gson().toJson(old), legacyOperationLog = log, legacySourceMetadataJson = metadata)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        val upgraded = LegacyActionReplayUpgrade.apply(saved, old)
        assertEquals(true, upgraded.first().arguments["legacy_keyboard"])
        assertEquals(old.last(), upgraded.last())
        assertEquals(true, LegacyActionReplayUpgrade.apply(saved.copy(legacySourceMetadataJson = null), old).first().arguments["legacy_keyboard"])
        assertEquals(old, LegacyActionReplayUpgrade.apply(saved.copy(legacySourceMetadataJson = "{}"), old))
        val mismatch = old.toMutableList().apply { this[1] = this[1].copy(toolName = "phone_home") }
        val changed = saved.copy(stepsJson = Gson().toJson(mismatch))
        assertEquals(mismatch, LegacyActionReplayUpgrade.apply(changed.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(changed)), mismatch))
        val badId = old.toMutableList().apply { this[0] = this[0].copy(id = "not-a-uuid") }
        val badCase = saved.copy(stepsJson = Gson().toJson(badId))
        assertEquals(badId, LegacyActionReplayUpgrade.apply(badCase.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(badCase)), badId))

        val groupedLog = """{"steps":[{"operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false,"operationParam":{"text":"a1"}}},{"operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"query"}},"operationNode":{"nodeType":"AccessibilityNodeTree","resourceId":"search"}}]}"""
        val groupedSource = source.deepCopy().apply { addProperty("operationLog", groupedLog) }
        val grouped = SoloPiCaseConverter.convert(listOf(groupedSource)).cases.single().steps.map {
            if (it.toolName == "phone_input_text") it.copy(arguments = it.arguments - "legacy_keyboard") else it
        }
        val groupedRaw = case.copy(targetPackage = null, stepsJson = Gson().toJson(grouped), legacyOperationLog = groupedLog, legacySourceMetadataJson = metadata)
        val groupedSaved = groupedRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(groupedRaw))
        assertEquals(true, LegacyActionReplayUpgrade.apply(groupedSaved, grouped).first().arguments["legacy_keyboard"])
        val broken = grouped.toMutableList().apply { this[2] = this[2].copy(id = java.util.UUID.randomUUID().toString() + "-input") }
        val brokenRaw = groupedSaved.copy(stepsJson = Gson().toJson(broken))
        assertEquals(broken, LegacyActionReplayUpgrade.apply(brokenRaw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(brokenRaw)), broken))
    }

    @Test
    fun fingerprintTracksExecutionRelevantChanges() {
        val fingerprint = ReplayCaseFingerprint.of(case)
        assertEquals(64, fingerprint.length)
        ReplayCaseFingerprint.validate(case.copy(updatedAt = 42), fingerprint)
        assertNotEquals(fingerprint, ReplayCaseFingerprint.of(case.copy(stepsJson = "[{}]")))
        assertNotEquals(fingerprint, ReplayCaseFingerprint.of(case.copy(targetPackage = "com.example.other")))
        assertThrows(IllegalStateException::class.java) {
            ReplayCaseFingerprint.validate(case.copy(parameterConfigJson = "{}"), fingerprint)
        }
        assertThrows(IllegalArgumentException::class.java) { ReplayCaseFingerprint.validate(case, "BAD") }
    }

    @Test
    fun aPreparationFailureCannotBeReportedAsPassed() {
        assertEquals(TestStatus.FAILED, ReplayRunStatus.aggregate(listOf(TestStatus.PASSED, TestStatus.ABORTED), false, false))
        assertEquals(TestStatus.ABORTED, ReplayRunStatus.aggregate(listOf(TestStatus.PASSED), true, false))
        assertEquals(TestStatus.PASSED, ReplayRunStatus.aggregate(listOf(TestStatus.PASSED), false, false))
    }

    @Test
    fun targetOverrideRemapsKnownPackageAndResourceIdsWithoutMutatingTheCase() {
        val steps = listOf(
            TestStep(toolName = "phone_open_app", arguments = mapOf("package_name" to "com.example.app")),
            TestStep(toolName = "phone_click_element", arguments = mapOf("resource_id" to "com.example.app:id/login"),
                assertion = TestAssertion("element_exists", mapOf("locator" to mapOf("resource_id" to "com.example.app:id/login"))))
        )
        val (effectiveCase, effectiveSteps) = ReplayTargetOverride.apply(case, steps, "com.example.other", true)
        assertEquals("com.example.other", effectiveCase.targetPackage)
        assertEquals("com.example.other", effectiveSteps[0].arguments["package_name"])
        assertEquals("com.example.other:id/login", effectiveSteps[1].arguments["resource_id"])
        val locator = effectiveSteps[1].assertion!!.params["locator"] as Map<*, *>
        assertEquals("com.example.other:id/login", locator["resource_id"])
        assertEquals("com.example.app", case.targetPackage)
        assertEquals("com.example.app", steps[0].arguments["package_name"])
    }

    @Test
    fun targetOverrideRejectsDisabledSettingAndAmbiguousActions() {
        val original = TestStep(toolName = "phone_open_app", arguments = mapOf("package_name" to "com.example.app"))
        assertThrows(IllegalArgumentException::class.java) {
            ReplayTargetOverride.apply(case, listOf(original), "com.example.other", false)
        }
        val other = TestStep(toolName = "phone_open_app", arguments = mapOf("package_name" to "com.external.app"))
        assertThrows(IllegalArgumentException::class.java) {
            ReplayTargetOverride.apply(case, listOf(original, other), "com.example.other", true)
        }
        val dynamic = TestStep(toolName = "phone_open_app", arguments = mapOf("package_name" to "${'$'}{target}"))
        assertThrows(IllegalArgumentException::class.java) {
            ReplayTargetOverride.apply(case, listOf(dynamic), "com.example.other", true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplayTargetOverride.apply(case, listOf(TestStep(toolName = "phone_open_scheme")), "com.example.other", true)
        }
    }
}
