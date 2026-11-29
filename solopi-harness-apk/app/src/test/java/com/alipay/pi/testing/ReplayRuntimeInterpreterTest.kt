package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import org.junit.Assert.fail

class ReplayRuntimeInterpreterTest {
    @Test fun legacySearchPreflightSkipsWholeGroupAndRespectsContinue() = runBlocking {
        val source = """{"caseName":"search","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"hello"}},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps.toMutableList().apply {
            this[0] = this[0].copy(continueOnFailure = true)
            add(TestStep(toolName = "phone_press_back"))
        }
        val executed = mutableListOf<TestStep>()
        val recorded = mutableListOf<Pair<String, Boolean>>()
        val delegate = hooks(executed, recorded)
        val blocked = object : ReplayRuntimeInterpreter.Hooks by delegate {
            override fun legacySearchPreflightError() = "local ADB required"
        }
        assertTrue(ReplayRuntimeInterpreter(steps).run(blocked).completed)
        assertEquals(listOf("phone_press_back"), executed.map { it.toolName })
        assertEquals(false, recorded.single().second)
        executed.clear()
        assertTrue(ReplayRuntimeInterpreter(steps).run(delegate).completed)
        assertEquals(listOf("phone_click_element_at", "phone_legacy_replace_text", "phone_press_enter", "phone_hide_keyboard_if_visible", "phone_press_back"), executed.map { it.toolName })
    }
    @Test fun emptyCaptureInputDoesNotClickAndCanContinue() = runBlocking {
        val source = """{"caseName":"input","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"INPUT","encrypt":false,"operationParam":{"text":"${'$'}{value}"}},"operationNode":{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps.toMutableList().apply {
            this[0] = this[0].copy(continueOnFailure = true, arguments = this[0].arguments - "legacy_node_mode" - "legacy_node_missing")
            add(TestStep(toolName = "phone_press_back"))
        }
        val executed = mutableListOf<TestStep>()
        val recorded = mutableListOf<Pair<String, Boolean>>()
        assertTrue(ReplayRuntimeInterpreter(steps, mapOf("value" to "")).run(hooks(executed, recorded)).completed)
        assertEquals(listOf("phone_press_back"), executed.map { it.toolName })
        assertEquals(false, recorded.single().second)
        executed.clear()
        assertTrue(ReplayRuntimeInterpreter(steps, mapOf("value" to " ")).run(hooks(executed)).completed)
        assertEquals(listOf("phone_click_image", "phone_legacy_replace_text", "phone_hide_keyboard_if_visible", "phone_press_back"), executed.map { it.toolName })
    }
    @Test fun failedLegacySearchReplacementDoesNotSubmit() = runBlocking {
        val source = """{"caseName":"input","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"hello"}},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps.toMutableList().apply {
            this[1] = this[1].copy(continueOnFailure = true)
            add(TestStep(toolName = "phone_press_back"))
        }
        val executed = mutableListOf<TestStep>()
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean { executed.add(step); return true }
            override fun lastExecutionSucceeded() = executed.last().toolName != "phone_legacy_replace_text"
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        assertTrue(ReplayRuntimeInterpreter(steps).run(hooks).completed)
        assertEquals(listOf("phone_click_element_at", "phone_legacy_replace_text", "phone_press_back"), executed.map { it.toolName })
    }
    @Test fun failedLegacyInputFocusSkipsItsRemainingActions() = runBlocking {
        for (action in listOf("INPUT", "INPUT_SEARCH")) {
            val source = """{"caseName":"input","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"$action","encrypt":false,"operationParam":{"text":"hello"}},"operationNode":{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}}]}}"""
            val result = SoloPiCaseConverter.convert(source)
            assertTrue(result.error, result.isSuccess)
            val steps = result.cases.single().steps.toMutableList().apply {
                this[0] = this[0].copy(continueOnFailure = true, arguments = this[0].arguments - "legacy_node_mode" - "legacy_node_missing")
                add(TestStep(toolName = "phone_press_back"))
            }
            val executed = mutableListOf<TestStep>()
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean { executed.add(step); return true }
                override fun lastExecutionSucceeded() = false
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String) = emptyMap<String, String>()
            }
            assertTrue(ReplayRuntimeInterpreter(steps).run(hooks).completed)
            assertEquals(listOf("phone_click_image", "phone_press_back"), executed.map { it.toolName })
            val mismatched = result.cases.single().steps.toMutableList().apply {
                this[0] = this[0].copy(continueOnFailure = true)
                add(TestStep(toolName = "phone_press_back"))
            }
            executed.clear()
            val recorded = mutableListOf<Pair<String, Boolean>>()
            assertTrue(ReplayRuntimeInterpreter(mismatched).run(this@ReplayRuntimeInterpreterTest.hooks(executed, recorded)).completed)
            assertEquals(listOf("phone_press_back"), executed.map { it.toolName })
            assertEquals(false, recorded.single().second)
        }
    }
    @Test fun modeMismatchWithContinueSkipsEntireLegacyInput() = runBlocking {
        val source = """{"caseName":"mode","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"CLICK_AND_INPUT","encrypt":false,"operationParam":{"text":"hello"}},"operationNode":{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps.toMutableList().apply {
            this[0] = this[0].copy(continueOnFailure = true)
            add(TestStep(toolName = "phone_press_back"))
        }
        val executed = mutableListOf<TestStep>()
        val internal = mutableListOf<Pair<String, Boolean>>()
        assertTrue(ReplayRuntimeInterpreter(steps).run(hooks(executed, internal)).completed)
        assertEquals(listOf("phone_press_back"), executed.map { it.toolName })
        assertEquals(false, internal.single().second)
    }
    @Test fun missingLegacyClickInputTextUsesEmptyGuard() = runBlocking {
        val source = """{"caseName":"missing","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"CLICK_AND_INPUT","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val executed = mutableListOf<TestStep>()
        assertTrue(ReplayRuntimeInterpreter(converted.cases.single().steps).run(hooks(executed)).completed)
        assertEquals(listOf("phone_get_element"), executed.map { it.toolName })
    }
    @Test fun emptyLegacyInputRespectsScreenshotModeAndDynamicScope() = runBlocking {
        val source = """{"caseName":"scope","operationLog":{"steps":[
          {"operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"captureMode"}}},
          {"operationMethod":{"actionEnum":"IF","encrypt":false,"operationParam":{"check":"${'$'}{condition}=yes","scope":"${'$'}{size}"}}},
          {"operationMethod":{"actionEnum":"CLICK_AND_INPUT","encrypt":false,"operationParam":{"text":"${'$'}{value}"}},"operationNode":{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}},
          {"operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}}]}}"""
        val result = SoloPiCaseConverter.convert(source)
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        val executed = mutableListOf<TestStep>()
        val variables = mapOf("condition" to "yes", "size" to "1", "value" to "")
        assertTrue(ReplayRuntimeInterpreter(steps, variables).run(hooks(executed)).completed)
        assertEquals(listOf("phone_assert_image", "phone_wait"), executed.map { it.toolName })
        assertEquals("dGVtcGxhdGU=", executed.first().arguments["template_base64"])
        executed.clear()
        assertTrue(ReplayRuntimeInterpreter(steps, variables + ("condition" to "no")).run(hooks(executed)).completed)
        assertEquals(listOf("phone_wait"), executed.map { it.toolName })
    }
    @Test fun emptyLegacyClickInputVerifiesTargetWithoutChangingIt() = runBlocking {
        fun convert(text: String): List<TestStep> {
            val source = com.google.gson.JsonParser.parseString("""{"caseName":"input","operationLog":{"steps":[{"operationMethod":{"actionEnum":"CLICK_AND_INPUT","encrypt":false,"operationParam":{"text":"placeholder"}},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}}""").asJsonObject
            source.getAsJsonObject("operationLog").getAsJsonArray("steps")[0].asJsonObject
                .getAsJsonObject("operationMethod").getAsJsonObject("operationParam").addProperty("text", text)
            val result = SoloPiCaseConverter.convert(listOf(source))
            assertTrue(result.error, result.isSuccess)
            return result.cases.single().steps
        }
        for ((text, variables) in listOf("" to emptyMap(), "${'$'}{value}" to mapOf("value" to ""))) {
            val executed = mutableListOf<TestStep>()
            assertTrue(ReplayRuntimeInterpreter(convert(text), variables).run(hooks(executed)).completed)
            assertEquals(listOf("phone_get_element"), executed.map { it.toolName })
        }
        val executed = mutableListOf<TestStep>()
        assertTrue(ReplayRuntimeInterpreter(convert("${'$'}{value}"), mapOf("value" to "hello")).run(hooks(executed)).completed)
        assertEquals(listOf("phone_click_element_at", "phone_legacy_replace_text", "phone_hide_keyboard_if_visible"), executed.map { it.toolName })
        assertFalse(executed.first().arguments.containsKey("legacy_empty_input_text"))
        val verifyFailure = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean { executed += step; return false }
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        executed.clear()
        assertFalse(ReplayRuntimeInterpreter(convert("" )).run(verifyFailure).completed)
        assertEquals(listOf("phone_get_element"), executed.map { it.toolName })
        val continueOnFailure = convert("").toMutableList().apply {
            this[0] = this[0].copy(continueOnFailure = true)
            add(TestStep(toolName = "phone_press_back"))
        }
        executed.clear()
        val continuingHooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean { executed += step; return true }
            override fun lastExecutionSucceeded() = false
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        assertTrue(ReplayRuntimeInterpreter(continueOnFailure).run(continuingHooks).completed)
        assertEquals(listOf("phone_get_element", "phone_press_back"), executed.map { it.toolName })
        val nonemptyFailure = convert("hello").toMutableList().apply {
            this[0] = this[0].copy(continueOnFailure = true)
            add(TestStep(toolName = "phone_press_back"))
        }
        executed.clear()
        assertTrue(ReplayRuntimeInterpreter(nonemptyFailure).run(continuingHooks).completed)
        assertEquals(listOf("phone_click_element_at", "phone_press_back"), executed.map { it.toolName })
        val edited = convert("").toMutableList().apply {
            this[1] = this[1].copy(arguments = mapOf("text" to "edited"))
        }
        executed.clear()
        assertFalse(ReplayRuntimeInterpreter(edited).run(hooks(executed)).completed)
        assertTrue(executed.isEmpty())
        val reordered = convert("").toMutableList().apply {
            this[1] = this[1].copy(id = "other-input")
        }
        assertFalse(ReplayRuntimeInterpreter(reordered).run(hooks(executed)).completed)
        assertTrue(executed.isEmpty())
    }
    @Test fun dynamicCoordinateFallbackUsesBoundsOrAbsolutePixelsAndRejectsInvalidValues() = runBlocking {
        fun convert(action: String, bounds: String?): List<TestStep> {
            val node = bounds?.let { ",\"operationNode\":{\"nodeBound\":$it}" }.orEmpty()
            val text = if (action == "MULTI_CLICK") "2" else "hello"
            val source = """{"caseName":"coordinate","operationLog":{"steps":[{"stepId":"a","operationMethod":{"actionEnum":"$action","encrypt":false,"operationParam":{"text":"$text","localClickPos":"${'$'}{position}"}}$node}]}}"""
            val result = SoloPiCaseConverter.convert(source)
            assertTrue(result.error, result.isSuccess)
            return result.cases.single().steps
        }
        for (action in listOf("CLICK", "LONG_CLICK", "MULTI_CLICK", "CLICK_AND_INPUT", "INPUT_SEARCH")) {
            for ((bounds, position, expected) in listOf(
                Triple(null, "123,456", 123 to 456),
                Triple("{\"left\":10,\"top\":20,\"right\":110,\"bottom\":220}", "0.25,0.75", 35 to 170)
            )) {
                val steps = convert(action, bounds)
                val executed = mutableListOf<TestStep>()
                assertTrue(ReplayRuntimeInterpreter(steps, mapOf("position" to position)).run(hooks(executed)).completed)
                assertEquals(expected.first, executed.first().arguments["x"])
                assertEquals(expected.second, executed.first().arguments["y"])
                assertFalse(executed.first().arguments.keys.any { it.startsWith("legacy_") })
                for (bad in listOf(null, "NaN,2", "-1,0", "1,2,3", if (bounds == null) "1,50" else "1.1,0.5")) {
                    executed.clear()
                    assertFalse(ReplayRuntimeInterpreter(steps, bad?.let { mapOf("position" to it) } ?: emptyMap()).run(hooks(executed)).completed)
                    assertTrue(executed.isEmpty())
                }
            }
        }
    }

    @Test fun dynamicLocalPositionsResolveBeforeAnyNodeAction() = runBlocking {
        fun convert(action: String, position: String): List<TestStep> {
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "dynamic-position")
                add("operationLog", com.google.gson.JsonObject().apply { add("steps", com.google.gson.JsonArray().apply {
                    add(com.google.gson.JsonObject().apply {
                        addProperty("stepId", "target")
                        add("operationMethod", com.google.gson.JsonObject().apply {
                            addProperty("actionEnum", action); addProperty("encrypt", false)
                            add("operationParam", com.google.gson.JsonObject().apply {
                                addProperty("localClickPos", position); addProperty("text", if (action == "MULTI_CLICK") "2" else "hello")
                            })
                        })
                        add("operationNode", com.google.gson.JsonObject().apply {
                            addProperty("nodeType", "AccessibilityNodeTree"); addProperty("className", "android.widget.TextView"); addProperty("text", "target")
                        })
                    })
                }) })
            }
            val result = SoloPiCaseConverter.convert(listOf(source))
            assertTrue(result.error, result.isSuccess)
            return result.cases.single().steps
        }
        for (action in listOf("CLICK", "CLICK_IF_EXISTS", "LONG_CLICK", "MULTI_CLICK", "CLICK_AND_INPUT", "INPUT_SEARCH")) {
            val steps = convert(action, "${'$'}{position}")
            val executed = mutableListOf<TestStep>()
            assertTrue(action, ReplayRuntimeInterpreter(steps, mapOf("position" to "0.25,0.75")).run(hooks(executed)).completed)
            assertEquals(0.25, executed.first().arguments["fraction_x"])
            assertEquals(0.75, executed.first().arguments["fraction_y"])
            assertFalse(executed.first().arguments.containsKey("legacy_local_position"))
            for (bad in listOf(null, "NaN,0.2", "1.1,0.2", "0.2", "0.2,0.3,0.4")) {
                executed.clear()
                val variables = bad?.let { mapOf("position" to it) } ?: emptyMap()
                assertFalse("$action: $bad", ReplayRuntimeInterpreter(steps, variables).run(hooks(executed)).completed)
                assertTrue(executed.isEmpty())
            }
            val components = convert(action, "${'$'}{x},${'$'}{y}")
            executed.clear()
            assertTrue(ReplayRuntimeInterpreter(components, mapOf("x" to "0.1", "y" to "0.9")).run(hooks(executed)).completed)
            assertEquals(0.1, executed.first().arguments["fraction_x"])
            assertEquals(0.9, executed.first().arguments["fraction_y"])
        }
    }

    @Test fun variableNodeScrollResolvesBeforeDispatch() = runBlocking {
        val source = """{"caseName":"variable scroll","operationLog":{"steps":[
            {"stepId":"scroll","operationMethod":{"actionEnum":"SCROLL_TO_TOP","encrypt":false,"operationParam":{"localClickPos":"${'$'}{position}","text":"75"}},"operationNode":{"description":"list"}}
        ]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps
        val executed = mutableListOf<TestStep>()
        assertTrue(ReplayRuntimeInterpreter(steps, mapOf("position" to "0.25,0.75")).run(hooks(executed)).completed)
        assertEquals("phone_scroll", executed.single().toolName)
        assertEquals(0.25, executed.single().arguments["node_fraction_x"])
        assertEquals(0.75, executed.single().arguments["node_fraction_y"])
        for (bad in listOf(null, "NaN,0.5", "1.1,0.5", "0.5")) {
            executed.clear()
            val variables = bad?.let { mapOf("position" to it) } ?: emptyMap()
            assertFalse(ReplayRuntimeInterpreter(steps, variables).run(hooks(executed)).completed)
            assertTrue("Invalid position must not be dispatched", executed.isEmpty())
        }
    }

    @Test fun dynamicControlExpressionsCanResolveToNodeAssertions() = runBlocking {
        fun convert(action: String, expected: String? = "target", includeNode: Boolean = true): List<TestStep> {
            val params = com.google.gson.JsonObject().apply {
                addProperty("check", "${'$'}{predicate}")
                if (action in setOf("IF", "WHILE")) addProperty("scope", "1")
                expected?.let { addProperty("assertInputContent", it); addProperty("assertMode", "assert_accurate") }
            }
            val step = com.google.gson.JsonObject().apply {
                addProperty("stepId", "condition")
                add("operationMethod", com.google.gson.JsonObject().apply { addProperty("actionEnum", action); addProperty("encrypt", false); add("operationParam", params) })
                if (includeNode) add("operationNode", com.google.gson.JsonObject().apply { addProperty("nodeType", "AccessibilityNodeTree"); addProperty("className", "android.widget.TextView"); addProperty("text", "target") })
            }
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "dynamic-condition")
                add("operationLog", com.google.gson.JsonObject().apply { add("steps", com.google.gson.JsonArray().apply {
                    add(step)
                    if (action in setOf("IF", "WHILE")) add(com.google.gson.JsonParser.parseString("""{"stepId":"body","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}}"""))
                }) })
            }
            val converted = SoloPiCaseConverter.convert(listOf(source))
            assertTrue(converted.error, converted.isSuccess)
            return converted.cases.single().steps
        }
        suspend fun run(steps: List<TestStep>, predicate: String, text: String = "target"): Pair<Boolean, List<TestStep>> {
            val executed = mutableListOf<TestStep>()
            val result = ReplayRuntimeInterpreter(steps, mapOf("predicate" to predicate)).run(hooks(executed, node = mapOf("text" to text)))
            return result.completed to executed
        }
        for (action in listOf("CHECK", "CHECK_NODE", "IF")) assertTrue(run(convert(action), "assert::assert").first)
        val branch = run(convert("IF"), "assert::assert")
        assertEquals(listOf("phone_wait"), branch.second.map { it.toolName })
        val skipped = run(convert("WHILE", expected = "other"), "assert::assert")
        assertTrue(skipped.first)
        assertTrue(skipped.second.isEmpty())
        assertFalse(run(convert("IF"), "assert::unknown").first)
        assertFalse(run(convert("CHECK", expected = null), "assert::assert").first)
        assertFalse(run(convert("CHECK", includeNode = false), "assert::assert").first)
        assertTrue(run(convert("IF"), "1=1").first)
    }

    @Test fun dynamicLegacyScopeCountsWholeExpandedSourceStepsAndRejectsEdits() = runBlocking {
        val source = """{"caseName":"scope","operationLog":{"steps":[
            {"stepId":"if","operationMethod":{"actionEnum":"IF","encrypt":false,"operationParam":{"check":"${'$'}{condition}=yes","scope":"${'$'}{size}"}}},
            {"stepId":"input","operationMethod":{"actionEnum":"CLICK_AND_INPUT","encrypt":false,"operationParam":{"text":"hello"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","text":"target"}},
            {"stepId":"after","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps
        assertTrue(steps.size > 3)
        suspend fun run(size: String?, condition: String, sourceSteps: List<TestStep> = steps): Pair<Boolean, List<TestStep>> {
            val executed = mutableListOf<TestStep>()
            val variables = mapOf("condition" to condition) + (size?.let { mapOf("size" to it) } ?: emptyMap())
            return ReplayRuntimeInterpreter(sourceSteps, variables).run(hooks(executed)).completed to executed
        }
        val skipped = run("1", "no")
        assertTrue(skipped.first)
        assertEquals(listOf("phone_wait"), skipped.second.map { it.toolName })
        val included = run("1", "yes")
        assertTrue(included.first)
        assertEquals(steps.size - 1, included.second.size)
        assertTrue(included.second.none { it.arguments.containsKey("legacy_group_index") })
        val gson = com.google.gson.Gson()
        val restored: List<TestStep> = gson.fromJson(gson.toJson(steps), object : com.google.gson.reflect.TypeToken<List<TestStep>>() {}.type)
        val persisted = run("1", "no", restored)
        assertTrue(persisted.first)
        assertEquals(listOf("phone_wait"), persisted.second.map { it.toolName })
        for (value in listOf(null, "-1", "20", "bad")) assertFalse(run(value, "no").first)
        assertFalse(run("1", "yes", steps.toMutableList().apply { removeAt(2) }).first)
        assertFalse(run("1", "yes", steps.toMutableList().apply { val a = this[1]; this[1] = this[2]; this[2] = a }).first)
        assertFalse(run("1", "yes", steps.toMutableList().apply { this[0] = this[0].copy(arguments = this[0].arguments + ("legacy_scope_expr" to 1)) }).first)
        assertEquals(listOf("phone_wait"), ReplayControlFlow.expand(steps, mapOf("size" to "1", "condition" to "no")).steps.map { it.toolName })
    }

    @Test fun dynamicLegacyWhileScopeIsFixedBeforeBodyChangesVariable() = runBlocking {
        val source = """{"caseName":"scope-loop","operationLog":{"steps":[
            {"stepId":"loop","operationMethod":{"actionEnum":"WHILE","encrypt":false,"operationParam":{"check":"loop::2","scope":"${'$'}{size}"}}},
            {"stepId":"change","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"size","allocValue":"0","allocType":"0"}}},
            {"stepId":"inside","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}},
            {"stepId":"after","operationMethod":{"actionEnum":"BACK","encrypt":false}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps
        val executed = mutableListOf<TestStep>()
        val result = ReplayRuntimeInterpreter(steps, mapOf("size" to "2")).run(hooks(executed))
        assertTrue(result.completed)
        assertEquals(listOf("phone_wait", "phone_wait", "phone_press_back"), executed.map { it.toolName })
        assertEquals("0", result.variables["size"])
        assertEquals(listOf("phone_wait", "phone_wait", "phone_press_back"),
            ReplayControlFlow.expand(steps, mapOf("size" to "2")).steps.map { it.toolName })
    }

    @Test fun nestedDynamicScopesStayInsideTheirContainingBlock() = runBlocking {
        val source = """{"caseName":"nested","operationLog":{"steps":[
            {"stepId":"outer","operationMethod":{"actionEnum":"IF","encrypt":false,"operationParam":{"check":"1=1","scope":"${'$'}{outer}"}}},
            {"stepId":"inner","operationMethod":{"actionEnum":"IF","encrypt":false,"operationParam":{"check":"1=1","scope":"${'$'}{inner}"}}},
            {"stepId":"body","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}},
            {"stepId":"after","operationMethod":{"actionEnum":"BACK","encrypt":false}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps
        val executed = mutableListOf<TestStep>()
        val valid = ReplayRuntimeInterpreter(steps, mapOf("outer" to "2", "inner" to "1")).run(hooks(executed))
        assertTrue(valid.completed)
        assertEquals(listOf("phone_wait", "phone_press_back"), executed.map { it.toolName })
        executed.clear()
        val crossed = ReplayRuntimeInterpreter(steps, mapOf("outer" to "1", "inner" to "1")).run(hooks(executed))
        assertFalse(crossed.completed)
        assertTrue(executed.isEmpty())
    }

    @Test fun importedLoopCountResolvesOncePerEntry() = runBlocking {
        val source = """{"caseName":"loop","operationLog":{"steps":[
            {"stepId":"loop","operationMethod":{"actionEnum":"WHILE","encrypt":false,"operationParam":{"check":"loop::${'$'}{count}","scope":"2"}}},
            {"stepId":"change","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"count","allocValue":"0","allocType":"0"}}},
            {"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val steps = converted.cases.single().steps
        val executed = mutableListOf<TestStep>()
        val result = ReplayRuntimeInterpreter(steps, mapOf("count" to "2")).run(hooks(executed))
        assertTrue(result.completed)
        assertEquals(listOf("phone_wait", "phone_wait"), executed.map { it.toolName })
        assertEquals("0", result.variables["count"])
        val expanded = ReplayControlFlow.expand(steps, mapOf("count" to "2"))
        assertEquals(2, expanded.steps.size)
        for (value in listOf(null, "-1", "invalid")) {
            val variables = value?.let { mapOf("count" to it) } ?: emptyMap()
            val rejected = ReplayRuntimeInterpreter(steps, variables).run(hooks(mutableListOf()))
            assertFalse(rejected.completed)
        }
        assertTrue(ReplayRuntimeInterpreter(steps, mapOf("count" to "0")).run(hooks(mutableListOf())).completed)
    }

    @Test fun importedAssignmentResolvesNameAndTypeBeforeWriting() = runBlocking {
        val source = """{"caseName":"assignment","operationLog":{"steps":[{"stepId":"let","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"${'$'}{name}","allocValue":"2+3","allocType":"${'$'}{kind}"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        suspend fun run(name: String, kind: String?): ReplayRuntimeInterpreter.Result {
            val variables = mapOf("name" to name) + (kind?.let { mapOf("kind" to it) } ?: emptyMap())
            return ReplayRuntimeInterpreter(converted.cases.single().steps, variables).run(hooks(mutableListOf()))
        }
        val integer = run("result", "0")
        assertTrue(integer.completed)
        assertEquals("5", integer.variables["result"])
        val string = run("result", "1")
        assertTrue(string.completed)
        assertEquals("23", string.variables["result"])
        for (kind in listOf(null, "", "2")) {
            val result = run("result", kind)
            assertFalse(result.completed)
            assertFalse(result.variables.containsKey("result"))
        }
        assertFalse(run("invalid-name", "0").completed)
        val expanded = ReplayControlFlow.expand(converted.cases.single().steps, mapOf("name" to "result", "kind" to "0"))
        assertEquals("5", expanded.variables["result"])
    }

    @Test fun importedNodeAssignmentUsesDynamicNameAndType() = runBlocking {
        val source = """{"caseName":"node-assignment","operationLog":{"steps":[{"stepId":"let","operationMethod":{"actionEnum":"LET_NODE","encrypt":false,"operationParam":{"allocKey":"${'$'}{name}","allocValue":"${'$'}{node.text}+1","allocType":"${'$'}{kind}"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"target"}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val result = ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("name" to "result", "kind" to "0"))
            .run(hooks(mutableListOf(), node = mapOf("text" to "41")))
        assertTrue(result.completed)
        assertEquals("42", result.variables["result"])
    }

    @Test fun internalNodeLookupsResolveCurrentVariablesRecursively() = runBlocking {
        val locator = mapOf("text" to "${'$'}{target}", "legacy_xpath" to "//${'$'}{klass}",
            "legacy_assistant_nodes" to listOf(mapOf("text" to "${'$'}{child}")))
        val locators = mutableListOf<Map<String, Any?>>()
        val executed = mutableListOf<TestStep>()
        val delegate = hooks(executed)
        val observer = object : ReplayRuntimeInterpreter.Hooks by delegate {
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String> {
                locators += locator
                return mapOf("text" to locator.getValue("text").toString())
            }
        }
        val assertArgs = arrayOf("locator" to locator, "expected" to "second", "mode" to "assert_accurate")
        val steps = listOf(
            step(ReplayControlFlow.SET_NODE_VARIABLE, "name" to "saved", "value" to "${'$'}{node.text}", "type" to "string", "locator" to locator),
            step(ReplayControlFlow.SET_VARIABLE, "name" to "target", "value" to "second", "type" to "string"),
            step(ReplayControlFlow.ASSERT_NODE, *assertArgs),
            step(ReplayControlFlow.CHECK, *assertArgs, "expression" to "assert::assert"),
            step(ReplayControlFlow.IF, *assertArgs, "expression" to "assert::assert", "scope" to 1),
            step("body"),
            step(ReplayControlFlow.WHILE, "locator" to locator, "expected" to "different", "mode" to "assert_accurate", "expression" to "assert::assert", "scope" to 1),
            step("never")
        )
        val result = ReplayRuntimeInterpreter(steps, mapOf("target" to "first", "klass" to "Label", "child" to "detail")).run(observer)
        assertTrue(result.completed)
        assertEquals("first", result.variables["saved"])
        assertEquals(listOf("first", "second", "second", "second", "second"), locators.map { it["text"] })
        assertTrue(locators.all { it["legacy_xpath"] == "//Label" })
        assertTrue(locators.all { ((it["legacy_assistant_nodes"] as List<*>).single() as Map<*, *>)["text"] == "detail" })
        assertEquals(listOf("body"), executed.map { it.toolName })
    }

    @Test fun invalidAssertionModeAbortsIfAndWhileInsteadOfSkipping() = runBlocking {
        suspend fun run(tool: String, mode: String?): Pair<Boolean, List<Pair<String, Boolean>>> {
            val internals = mutableListOf<Pair<String, Boolean>>()
            val guard = step(tool, "expression" to "assert::assert", "scope" to 1,
                "locator" to mapOf("text" to "target"), "expected" to "SoloPi", "mode" to "${'$'}{mode}")
            val values = mode?.let { mapOf("mode" to it) } ?: emptyMap()
            val result = ReplayRuntimeInterpreter(listOf(guard, step("body"), step("after")), values)
                .run(hooks(mutableListOf(), internals, node = mapOf("text" to "SoloPi AI")))
            return result.completed to internals
        }
        for (tool in listOf(ReplayControlFlow.IF, ReplayControlFlow.WHILE)) {
            for (mode in listOf(null, "unknown")) {
                val result = run(tool, mode)
                assertFalse(result.first)
                assertEquals(tool to false, result.second.single())
            }
            assertTrue(run(tool, "assert_accurate").first)
        }
    }

    @Test fun nodeAssertionsCanCheckSelectedFieldWithoutChangingLegacyDefaults() = runBlocking {
        val node = mapOf("text" to "Title", "subtreeText" to "Title details", "description" to "Accessible label", "resourceId" to "example:id/title")
        suspend fun run(field: String?, expected: String, currentNode: Map<String, String> = node): Boolean {
            val args = mutableMapOf<String, Any?>("locator" to mapOf("text" to "Title"), "expected" to expected, "mode" to "assert_accurate")
            if (field != null) args["field"] = field
            return ReplayRuntimeInterpreter(listOf(TestStep(toolName = ReplayControlFlow.ASSERT_NODE, arguments = args)))
                .run(hooks(mutableListOf(), node = currentNode)).completed
        }
        assertTrue(run(null, "Title details"))
        assertTrue(run("text", "Title"))
        assertTrue(run("description", "Accessible label"))
        assertTrue(run("resourceId", "example:id/title"))
        assertFalse(run("text", "Title details"))
        assertFalse(run("description", "", mapOf("text" to "Title")))
        assertFalse(run("unknown", "Title"))
    }

    @Test fun legacyAssertionModeVariablesDoNotFallBackToContains() = runBlocking {
        suspend fun run(tool: String, mode: String?): Boolean {
            val args = mutableMapOf<String, Any?>("locator" to mapOf("text" to "target"), "expected" to "SoloPi", "mode" to "${'$'}{mode}")
            if (tool == ReplayControlFlow.CHECK) args["expression"] = "assert::assert"
            val variables = mode?.let { mapOf("mode" to it) } ?: emptyMap()
            val step = TestStep(id = "assert", toolName = tool, arguments = args)
            return ReplayRuntimeInterpreter(listOf(step), variables).run(hooks(mutableListOf(), node = mapOf("text" to "SoloPi AI"))).completed
        }
        for (tool in listOf(ReplayControlFlow.ASSERT_NODE, ReplayControlFlow.CHECK)) {
            assertTrue(run(tool, "assert_contain"))
            assertFalse(run(tool, "assert_accurate"))
            assertFalse(run(tool, "unknown"))
            assertFalse(run(tool, null))
        }
    }

    @Test fun importedModeSwitchResolvesVariablesAndRejectsUnknownModes() = runBlocking {
        val source = """{"caseName":"mode","advanceSettings":{"descriptorMode":"captureMode"},"operationLog":{"steps":[{"stepId":"mode","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"${'$'}{mode}"}}},{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","text":"target"}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        suspend fun run(mode: String?): Pair<Boolean, List<TestStep>> {
            val executed = mutableListOf<TestStep>()
            val variables = mode?.let { mapOf("mode" to it) } ?: emptyMap()
            val result = ReplayRuntimeInterpreter(converted.cases.single().steps, variables).run(hooks(executed))
            return result.completed to executed
        }
        val valid = run("accessibilityMode")
        assertTrue(valid.first)
        assertEquals("phone_click_element_at", valid.second.single().toolName)
        for (value in listOf(null, "", "unsupported", "captureMode")) {
            val result = run(value)
            assertFalse(result.first)
            assertTrue(result.second.isEmpty())
        }
    }

    @Test fun legacyRecordingParametersResolveAndValidateAtExecution() = runBlocking {
        val source = """{"caseName":"record","operationLog":{"steps":[{"stepId":"start","operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecordScreen","resolution":"${'$'}{size}","INTENT_FRAME_RATE":"${'$'}{fps}","INTENT_VIDEO_BITRATE":"2500","INTENT_EXCEPT_DIFF":"${'$'}{threshold}"}}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        suspend fun run(variables: Map<String, String>): com.alipay.pi.data.model.ScreenRecordingConfig? {
            var config: com.alipay.pi.data.model.ScreenRecordingConfig? = null
            val delegate = hooks(mutableListOf())
            val observer = object : ReplayRuntimeInterpreter.Hooks by delegate {
                override suspend fun execute(step: TestStep): Boolean {
                    val raw = step.arguments["legacy_screen_config"] as Map<*, *>
                    config = runCatching { LegacyScreenRecordingOptions.parse(raw.entries.associate { it.key as String to it.value as String }) }.getOrNull()
                    return config != null
                }
            }
            val result = ReplayRuntimeInterpreter(conversion.cases.single().steps, variables).run(observer)
            assertEquals(config != null, result.completed)
            return config
        }
        val values = mapOf("size" to "720x480", "fps" to "30", "threshold" to "0.2")
        val config = requireNotNull(run(values))
        assertEquals(720, config.outputWidth)
        assertEquals(480, config.outputHeight)
        assertEquals(30, config.frameRate)
        assertEquals(2500, config.bitrateKbps)
        assertEquals(0.2, config.differenceThresholdPercent, 0.0)
        assertEquals(null, run(values - "fps"))
        assertEquals(null, run(values + ("size" to "721x480")))
        assertEquals(null, run(values + ("threshold" to "NaN")))
        assertEquals(null, run(values + ("fps" to "121")))
    }

    @Test fun importedPerformanceItemsResolveAtExecutionAndRejectInvalidValues() = runBlocking {
        val source = """{"caseName":"performance","targetAppPackage":"com.example.target","operationLog":{"steps":[{"stepId":"start","operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecord","checkList":"${'$'}{metrics},Memory"}}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        suspend fun run(value: String?): Pair<Boolean, Set<String>?> {
            var selected: Set<String>? = null
            val delegate = hooks(mutableListOf())
            val observer = object : ReplayRuntimeInterpreter.Hooks by delegate {
                override suspend fun execute(step: TestStep): Boolean {
                    selected = runCatching { PerformanceMetrics.parse(step.arguments["items"] as String,
                        requireNonEmptyEntries = step.arguments["legacy_strict_items"] == true) }.getOrNull()
                    return selected != null
                }
            }
            val variables = value?.let { mapOf("metrics" to it) } ?: emptyMap()
            return ReplayRuntimeInterpreter(conversion.cases.single().steps, variables).run(observer).completed to selected
        }
        assertEquals(true to setOf("CPU", "Memory"), run("cpu"))
        assertEquals(false to null, run("unknown"))
        assertEquals(false to null, run(""))
        assertEquals(false to null, run(null))
    }

    @Test fun importedAdvancedSettingControlsFirstLegacyNode() = runBlocking {
        val source = com.google.gson.JsonParser.parseString("""{
            "caseName":"case", "advanceSettings":{"descriptorMode":"captureMode"},
            "operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},
                "operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same"}}]}
        }""").asJsonObject
        val conversion = SoloPiCaseConverter.convert(listOf(source))
        assertTrue(conversion.error, conversion.isSuccess)
        val executed = mutableListOf<TestStep>()
        val internals = mutableListOf<Pair<String, Boolean>>()
        val result = ReplayRuntimeInterpreter(conversion.cases.single().steps).run(hooks(executed, internals))
        assertFalse(result.completed)
        assertTrue(executed.isEmpty())
        assertEquals("phone_click_element_at" to false, internals.last())
    }

    @Test fun initialModeIsAppliedBeforeStepsAndCanBeChanged() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val result = ReplayRuntimeInterpreter(listOf(
            step("capture", "legacy_initial_mode" to "captureMode", "legacy_node_mode" to "captureMode"),
            step(ReplayControlFlow.CHANGE_MODE, "mode" to "accessibilityMode"),
            step("accessibility", "legacy_node_mode" to "accessibilityMode")
        )).run(hooks(executed))
        assertTrue(result.completed)
        assertEquals(listOf("capture", "accessibility"), executed.map { it.toolName })
        assertTrue(executed.none { it.arguments.containsKey("legacy_initial_mode") })

        val rejected = ReplayRuntimeInterpreter(listOf(
            step("wrong", "legacy_initial_mode" to "captureMode", "legacy_node_mode" to "accessibilityMode")
        )).run(hooks(mutableListOf()))
        assertFalse(rejected.completed)
    }

    @Test fun removingFirstBusinessStepPreservesImportedInitialMode() = runBlocking {
        val source = com.google.gson.JsonParser.parseString("""{
            "caseName":"case", "advanceSettings":{"descriptorMode":"captureMode"},
            "operationLog":{"steps":[
                {"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"10"}}},
                {"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},
                    "operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same"}}]}
        }""").asJsonObject
        val converted = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps
        val edited = listOf(converted.first(), converted.last())
        val executed = mutableListOf<TestStep>()
        val result = ReplayRuntimeInterpreter(edited).run(hooks(executed))
        assertFalse(result.completed)
        assertTrue(executed.isEmpty())
    }
    @Test fun upgradedStoredCaseRejectsNodeFromWrongLocatorMode() = runBlocking {
        val log = """{"steps":[{"stepId":"mode","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"captureMode"}}},{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"same"}}]}"""
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", "case"); addProperty("caseDesc", "check"); addProperty("operationLog", log) }
        val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
            it.copy(arguments = it.arguments - "legacy_node_mode" - "legacy_node_missing")
        }
        val raw = com.alipay.pi.data.db.TestCaseEntity(name = "case", intent = "check", stepsJson = com.google.gson.Gson().toJson(old), legacyOperationLog = log)
        val upgraded = LegacyActionReplayUpgrade.apply(raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw)), old)
        val executed = mutableListOf<TestStep>()
        val internals = mutableListOf<Pair<String, Boolean>>()
        val result = ReplayRuntimeInterpreter(upgraded).run(hooks(executed, internals))
        assertFalse(result.completed)
        assertTrue(executed.isEmpty())
        assertEquals("phone_click_element_at" to false, internals.last())
    }

    @Test fun waitBeforeRunsBeforeInternalNodeReadAndCondition() = runBlocking {
        var value = "before"
        val worker = launch {
            kotlinx.coroutines.delay(30)
            value = "after"
        }
        val executed = mutableListOf<TestStep>()
        val delegate = hooks(executed)
        val observer = object : ReplayRuntimeInterpreter.Hooks by delegate {
            override suspend fun resolveNode(locator: Map<String, Any?>) = mapOf("text" to value)
        }
        val result = ReplayRuntimeInterpreter(listOf(
            step(ReplayControlFlow.CHECK, "expression" to "${'$'}{node.text}=after", "locator" to mapOf("text" to "fixture"))
                .copy(waitBeforeMs = 100),
            step(ReplayControlFlow.IF, "expression" to "${'$'}{node.text}=after", "locator" to mapOf("text" to "fixture"), "scope" to 1)
                .copy(waitBeforeMs = 20),
            step("executed")
        )).run(observer)
        worker.join()
        assertTrue(result.completed)
        assertEquals(listOf("executed"), executed.map { it.toolName })
    }

    @Test fun cancellingDuringWaitBeforeDoesNotExecuteStep() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val outcome = kotlinx.coroutines.withTimeoutOrNull(30) {
            ReplayRuntimeInterpreter(listOf(step("not-executed").copy(waitBeforeMs = 5_000))).run(hooks(executed))
        }
        assertEquals(null, outcome)
        assertTrue(executed.isEmpty())
    }

    @Test fun locatorModeFollowsExecutedBranchesAndRejectsWrongNodeProvider() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val internals = mutableListOf<Pair<String, Boolean>>()
        val result = ReplayRuntimeInterpreter(listOf(
            step(ReplayControlFlow.IF, "expression" to "1=2", "scope" to 1),
            step(ReplayControlFlow.CHANGE_MODE, "mode" to "captureMode"),
            step("first", "legacy_node_mode" to "accessibilityMode"),
            step(ReplayControlFlow.WHILE, "expression" to "loop::1", "scope" to 1),
            step(ReplayControlFlow.CHANGE_MODE, "mode" to "captureMode"),
            step("capture", "legacy_node_mode" to "captureMode"),
            step("wrong", "legacy_node_mode" to "accessibilityMode")
        )).run(hooks(executed, internals))
        assertFalse(result.completed)
        assertEquals(listOf("first", "capture"), executed.map { it.toolName })
        assertTrue(executed.none { it.arguments.containsKey("legacy_node_mode") })
        assertEquals("wrong" to false, internals.last())
    }

    @Test fun locatorMismatchSkipsOptionalClickAndRejectsNodeGuard() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val internals = mutableListOf<Pair<String, Boolean>>()
        val result = ReplayRuntimeInterpreter(listOf(
            step(ReplayControlFlow.CHANGE_MODE, "mode" to "captureMode"),
            step("optional", "legacy_node_mode" to "accessibilityMode", "legacy_node_missing" to "optional"),
            step(ReplayControlFlow.CHECK, "expression" to "${'$'}{node.text}=x", "locator" to mapOf("text" to "x"),
                "legacy_node_mode" to "accessibilityMode")
        )).run(hooks(executed, internals, node = mapOf("text" to "x")))
        assertFalse(result.completed)
        assertTrue(executed.isEmpty())
        assertEquals(listOf(ReplayControlFlow.CHANGE_MODE to true, "optional" to true, ReplayControlFlow.CHECK to false), internals)
    }

    @Test fun locatorMismatchWaitIsCancellableBeforeItsTimeout() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val outcome = kotlinx.coroutines.withTimeoutOrNull(30) {
            ReplayRuntimeInterpreter(listOf(
                step(ReplayControlFlow.CHANGE_MODE, "mode" to "captureMode"),
                step("wait", "legacy_node_mode" to "accessibilityMode", "legacy_node_missing" to "wait", "legacy_timeout_ms" to 5_000)
            )).run(hooks(executed))
        }
        assertEquals(null, outcome)
        assertTrue(executed.isEmpty())
    }

    @Test fun failedLocatorWaitReportsTimeSpentInAction() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val recorded = mutableListOf<Long>()
        val delegate = hooks(executed)
        val observer = object : ReplayRuntimeInterpreter.Hooks by delegate {
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long): Boolean {
                if (step.toolName == "wait") recorded += executionDurationMs
                return passed
            }
        }
        val result = ReplayRuntimeInterpreter(listOf(
            step(ReplayControlFlow.CHANGE_MODE, "mode" to "captureMode"),
            step("wait", "legacy_node_mode" to "accessibilityMode", "legacy_node_missing" to "wait", "legacy_timeout_ms" to 80)
        )).run(observer)
        assertFalse(result.completed)
        assertTrue(recorded.single() >= 70)
    }

    @Test fun providerUploadFollowsExecutedBranchAndResolvedVariables() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val steps = listOf(
            step("start_performance_session", "legacy_provider_context" to "performance", "legacy_provider_url" to "https://example.test/${'$'}{chosen}"),
            step(ReplayControlFlow.IF, "expression" to "1=2", "scope" to 1),
            step("start_performance_session", "legacy_provider_context" to "performance", "legacy_provider_url" to "https://example.test/skipped"),
            step("start_screen_recording", "legacy_provider_context" to "screen_recording", "legacy_provider_url" to "https://example.test/video"),
            step("stop_performance_session", "legacy_provider_context" to "performance"),
            step("stop_screen_recording", "legacy_provider_context" to "screen_recording")
        )
        val result = ReplayRuntimeInterpreter(steps, mapOf("chosen" to "executed")).run(hooks(executed))
        assertTrue(result.completed)
        assertEquals("https://example.test/executed", executed[2].arguments["upload_url"])
        assertEquals("https://example.test/video", executed[3].arguments["upload_url"])
        assertTrue(executed.all { !it.arguments.containsKey("legacy_provider_context") && !it.arguments.containsKey("legacy_provider_url") })
    }

    @Test fun continuedFailedStartDoesNotReplaceActiveUpload() = runBlocking {
        val executed = mutableListOf<TestStep>()
        var passed = true
        val delegate = hooks(executed)
        val observer = object : ReplayRuntimeInterpreter.Hooks by delegate {
            override suspend fun execute(step: TestStep): Boolean {
                executed += step
                passed = step.arguments["name"] != "failed"
                return true
            }
            override fun lastExecutionSucceeded(): Boolean = passed
        }
        val result = ReplayRuntimeInterpreter(listOf(
            step("start_performance_session", "legacy_provider_context" to "performance", "legacy_provider_url" to "https://example.test/first"),
            step("start_performance_session", "legacy_provider_context" to "performance", "legacy_provider_url" to "https://example.test/second", "name" to "failed"),
            step("stop_performance_session", "legacy_provider_context" to "performance")
        )).run(observer)
        assertTrue(result.completed)
        assertEquals("https://example.test/first", executed.last().arguments["upload_url"])
    }

    @Test fun legacyProviderWithoutUrlClearsEarlierDestination() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val result = ReplayRuntimeInterpreter(listOf(
            step("start_performance_session", "legacy_provider_context" to "performance", "legacy_provider_url" to "https://example.test/old"),
            step("start_performance_session", "legacy_provider_context" to "performance"),
            step("stop_performance_session", "legacy_provider_context" to "performance")
        )).run(hooks(executed))
        assertTrue(result.completed)
        assertFalse(executed.last().arguments.containsKey("upload_url"))
    }

    @Test fun successfulStopClearsDestinationBeforeNextStop() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val result = ReplayRuntimeInterpreter(listOf(
            step("start_performance_session", "legacy_provider_context" to "performance", "legacy_provider_url" to "https://example.test/first"),
            step("stop_performance_session", "legacy_provider_context" to "performance"),
            step("stop_performance_session", "legacy_provider_context" to "performance")
        )).run(hooks(executed))
        assertTrue(result.completed)
        assertEquals("https://example.test/first", executed[1].arguments["upload_url"])
        assertFalse(executed[2].arguments.containsKey("upload_url"))
    }

    @Test fun recordsOnlyEvaluatedBranchAndLoopDecisions() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val decisions = mutableListOf<Triple<String, Boolean, Int?>>()
        val delegate = hooks(executed)
        val instrumented = object : ReplayRuntimeInterpreter.Hooks by delegate {
            override fun recordDecision(step: TestStep, value: Boolean, completedIterations: Int?) {
                decisions += Triple(step.toolName, value, completedIterations)
            }
        }
        val result = ReplayRuntimeInterpreter(listOf(
            step(ReplayControlFlow.IF, "expression" to "1=2", "scope" to 1),
            step("skipped"),
            step(ReplayControlFlow.WHILE, "expression" to "loop::2", "scope" to 1),
            step("executed")
        )).run(instrumented)
        assertTrue(result.completed)
        assertEquals(listOf("executed", "executed"), executed.map { it.toolName })
        assertEquals(listOf(
            Triple(ReplayControlFlow.IF, false, null),
            Triple(ReplayControlFlow.WHILE, true, 0),
            Triple(ReplayControlFlow.WHILE, true, 1),
            Triple(ReplayControlFlow.WHILE, false, 2)
        ), decisions)
    }

    @Test
    fun cancellationDuringParameterLoadIsPropagatedWithoutExecutingLaterSteps() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val interpreter = ReplayRuntimeInterpreter(
            listOf(
                step(ReplayControlFlow.LOAD_VARIABLES, "url" to "https://example.test/params"),
                step("phone_press_back")
            )
        )
        val delegate = hooks(executed)
        val hooks = object : ReplayRuntimeInterpreter.Hooks by delegate {
            override suspend fun loadParameters(url: String): Map<String, String> {
                throw CancellationException("cancelled")
            }
        }
        try {
            interpreter.run(hooks)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertTrue(executed.isEmpty())
        }
    }

    @Test
    fun resolvesNodeAndRemoteVariablesBeforeExecutingLaterSteps() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val internals = mutableListOf<Pair<String, Boolean>>()
        val interpreter = ReplayRuntimeInterpreter(
            listOf(
                step(
                    ReplayControlFlow.SET_NODE_VARIABLE,
                    "name" to "title",
                    "value" to "${'$'}{node.text}",
                    "type" to "string",
                    "locator" to mapOf("resource_id" to "title")
                ),
                step(ReplayControlFlow.LOAD_VARIABLES, "url" to "https://example.test/params"),
                step(ReplayControlFlow.CHECK, "expression" to "${'$'}{environment}=prod"),
                step("phone_input_text", "text" to "${'$'}{title}-${'$'}{environment}")
            )
        )

        val result = interpreter.run(hooks(
            executed = executed,
            internals = internals,
            node = mapOf("text" to "SoloPi"),
            remote = mapOf("environment" to "prod")
        ))

        assertTrue(result.completed)
        assertEquals("SoloPi-prod", executed.single().arguments["text"])
        assertEquals("SoloPi", result.variables["title"])
        assertEquals("prod", result.variables["environment"])
        assertTrue(internals.all { it.second })
    }

    @Test
    fun reevaluatesWhileGuardAfterRuntimeVariableMutation() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val interpreter = ReplayRuntimeInterpreter(
            listOf(
                step(ReplayControlFlow.SET_VARIABLE, "name" to "count", "value" to "0", "type" to "integer"),
                step(ReplayControlFlow.WHILE, "expression" to "${'$'}{count}<3", "scope" to 2),
                step("phone_input_text", "text" to "${'$'}{count}"),
                step(ReplayControlFlow.SET_VARIABLE, "name" to "count", "value" to "${'$'}{count}+1", "type" to "integer")
            )
        )

        val result = interpreter.run(hooks(executed))

        assertTrue(result.completed)
        assertEquals(listOf("0", "1", "2"), executed.map { it.arguments["text"] })
        assertEquals("3", result.variables["count"])
    }

    @Test
    fun failedRuntimeCheckStopsReplay() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val internals = mutableListOf<Pair<String, Boolean>>()
        val interpreter = ReplayRuntimeInterpreter(
            listOf(
                step(ReplayControlFlow.CHECK, "expression" to "1=2"),
                step("phone_press_back")
            )
        )

        val result = interpreter.run(hooks(executed, internals))

        assertFalse(result.completed)
        assertTrue(executed.isEmpty())
        assertEquals(listOf(ReplayControlFlow.CHECK to false), internals)
    }

    @Test
    fun nodeAssertionCanDriveRuntimeIfGuard() = runBlocking {
        val executed = mutableListOf<TestStep>()
        val interpreter = ReplayRuntimeInterpreter(
            listOf(
                step(
                    ReplayControlFlow.IF,
                    "expression" to "assert::assert",
                    "scope" to 1,
                    "expected" to "40",
                    "mode" to "assert_dayu",
                    "locator" to mapOf("resource_id" to "total")
                ),
                step("phone_press_back")
            )
        )

        val result = interpreter.run(hooks(executed, node = mapOf("text" to "42", "subtreeText" to "42")))

        assertTrue(result.completed)
        assertEquals("phone_press_back", executed.single().toolName)
    }

    private fun hooks(
        executed: MutableList<TestStep>,
        internals: MutableList<Pair<String, Boolean>> = mutableListOf(),
        node: Map<String, String>? = null,
        remote: Map<String, String> = emptyMap()
    ) = object : ReplayRuntimeInterpreter.Hooks {
        override suspend fun execute(step: TestStep): Boolean {
            executed += step
            return true
        }

        override suspend fun recordInternal(
            step: TestStep,
            passed: Boolean,
            error: String?,
            observed: String?,
            executionDurationMs: Long
        ): Boolean {
            internals += step.toolName to passed
            return passed || step.continueOnFailure
        }

        override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = node

        override suspend fun loadParameters(url: String): Map<String, String> = remote
    }

    private fun step(name: String, vararg args: Pair<String, Any?>) = TestStep(
        toolName = name,
        arguments = mapOf(*args)
    )
}
