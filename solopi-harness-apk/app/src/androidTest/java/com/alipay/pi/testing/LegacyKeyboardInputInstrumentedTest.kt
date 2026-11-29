package com.alipay.pi.testing

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.UiClickMatcher
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyKeyboardInputInstrumentedTest {
    @Test fun dynamicNodePositionReplaysOnAdbFixture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableKeyboardAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree(): String {
                val result = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject()))
                return runCatching { JsonParser.parseString(result.content).asJsonObject.get("message").asString }.getOrDefault("")
            }
            withTimeout(10_000) { while (!tree().contains("Result:")) delay(100) }
            val source = """{"caseName":"dynamic-position","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false,"operationParam":{"localClickPos":"${'$'}{position}"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"b"}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            var executed = 0
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                    executed++
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
                }
                override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            assertFalse(ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("position" to "1.2,0.5")).run(hooks).completed)
            assertEquals(0, executed)
            assertFalse(tree().contains("Result: b"))
            assertTrue(ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("position" to "0.5,0.5")).run(hooks).completed)
            withTimeout(5_000) { while (!tree().contains("Result: b")) delay(100) }
        } finally { adb.disconnect() }
    }

    @Test fun legacyCoordinateFallbackClicksOnlyValidPosition() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableKeyboardAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree(): String {
                val result = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject()))
                return runCatching { JsonParser.parseString(result.content).asJsonObject.get("message").asString }.getOrDefault("")
            }
            withTimeout(10_000) { while (!tree().contains("Result:")) delay(100) }
            val match = UiClickMatcher.findInXml(tree(), UiClickMatcher.Query("b", null, null, exactText = true))
            val bounds = (match as UiClickMatcher.XmlResult.Found).bounds
            val x = (bounds.left + bounds.right) / 2
            val y = (bounds.top + bounds.bottom) / 2
            fun convert(position: String, node: String = ""): SoloPiCaseConverter.ConversionResult {
                val source = """{"caseName":"coordinate","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false,"operationParam":{"localClickPos":"$position"}}$node}]}}"""
                return SoloPiCaseConverter.convert(source)
            }
            assertFalse(convert("$x,invalid,$y").isSuccess)
            assertFalse(tree().contains("Result: b"))
            val converted = convert("${'$'}{point}")
            assertTrue(converted.error, converted.isSuccess)
            var executed = 0
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                    executed++
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
                }
                override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            assertFalse(ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("point" to "$x,invalid")).run(hooks).completed)
            assertEquals(0, executed)
            assertTrue(ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("point" to "$x,$y")).run(hooks).completed)
            assertTrue(tree().contains("Result: b"))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!tree().contains("Result:") || tree().contains("Result: b")) delay(100) }
            val node = ""","operationNode":{"nodeBound":{"left":${bounds.left},"top":${bounds.top},"right":${bounds.right},"bottom":${bounds.bottom}}}"""
            val bounded = convert("${'$'}{point}", node)
            assertTrue(bounded.error, bounded.isSuccess)
            assertTrue(ReplayRuntimeInterpreter(bounded.cases.single().steps, mapOf("point" to "0.5,0.5")).run(hooks).completed)
            assertTrue(tree().contains("Result: b"))
        } finally { adb.disconnect() }
    }

    @Test fun accessibilityKeyboardSequence() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableKeyboardAccessibility") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        verify(PhoneAutomationSkill(context))
    }

    @Test fun localAdbKeyboardSequence() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableKeyboardAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            verify(PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context)))
        } finally { adb.disconnect() }
    }

    private suspend fun verify(skill: PhoneAutomationSkill) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        suspend fun tree(): String {
            val result = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject()))
            return runCatching { JsonParser.parseString(result.content).asJsonObject.get("message").asString }.getOrDefault("")
        }
        suspend fun fixture(duplicate: Boolean) {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", duplicate).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!tree().contains("Result:")) delay(100) }
            delay(500)
        }
        suspend fun action(text: String, oldImport: Boolean = false): Boolean {
            val source = JsonObject().apply {
                addProperty("caseName", "keyboard")
                add("operationLog", JsonParser.parseString("""{"steps":[{"stepId":"key","operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false}}]}""").asJsonObject.apply {
                    getAsJsonArray("steps")[0].asJsonObject.getAsJsonObject("operationMethod").add("operationParam", JsonObject().apply { addProperty("text", text) })
                })
            }
            val converted = SoloPiCaseConverter.convert(source.toString())
            assertTrue(converted.error, converted.isSuccess)
            val current = converted.cases.single().steps.single()
            val step = if (!oldImport) current else {
                val old = current.copy(arguments = current.arguments - "legacy_keyboard")
                val stored = TestCaseEntity(name = "keyboard", intent = "", stepsJson = Gson().toJson(listOf(old)),
                    legacyOperationLog = source.getAsJsonObject("operationLog").toString())
                LegacyActionReplayUpgrade.apply(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)), listOf(old)).single()
            }
            val result = skill.execute(ToolCall("keyboard", step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
            return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
        }
        fixture(false)
        assertFalse(action("a\n"))
        assertFalse(tree().contains("Result: a"))
        assertFalse(action("z"))
        assertFalse(tree().contains("Result: z"))
        assertTrue(action("a1b", oldImport = true))
        assertTrue("The fixture must receive each key in order", tree().contains("Result: a1b"))
        fixture(false)
        assertTrue(action("a!中 b"))
        assertTrue("Punctuation, Chinese and space must be clicked in order", tree().contains("Result: a!中 b"))
        fixture(true)
        assertFalse(action("a"))
        val unchanged = tree()
        assertFalse(unchanged.contains("Result: a"))
        assertFalse(unchanged.contains("wrong"))
    }
}
