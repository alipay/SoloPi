package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingVariableStepFactoryTest {
    @Test fun assignmentsUseReplayValuesAndOriginalExpressionSemantics() = runBlocking {
        val first = requireNotNull(RecordingVariableStepFactory.create("prefix", "string", " A + B "))
        val second = requireNotNull(RecordingVariableStepFactory.create("total", "integer", "${'$'}{base}+2*3"))
        var text: Any? = null
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean { text = step.arguments["text"]; return true }
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        val use = TestStep(toolName = "phone_input_text", arguments = mapOf("text" to "${'$'}{prefix}:${'$'}{total}"))
        assertTrue(ReplayRuntimeInterpreter(listOf(first, second, use), mapOf("base" to "4")).run(hooks).completed)
        assertEquals("AB:10", text)
    }

    @Test fun rejectsInvalidNamesAndExpressions() {
        assertNull(RecordingVariableStepFactory.create("1bad", "string", "hello"))
        assertNull(RecordingVariableStepFactory.create("good", "unsupported", "hello"))
        assertNull(RecordingVariableStepFactory.create("good", "integer", "1+not-a-number"))
        assertNull(RecordingVariableStepFactory.create("good", "string", " "))
        assertNull(RecordingVariableStepFactory.create("good", "string", "x".repeat(4001)))
    }
}
