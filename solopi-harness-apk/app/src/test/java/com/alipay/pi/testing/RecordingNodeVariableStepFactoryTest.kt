package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingNodeVariableStepFactoryTest {
    private val node = RecordingNodeSelectionPolicy.Node(RecordingNodeSelectionPolicy.Bounds(0, 0, 10, 10),
        "demo:id/title", "before", null, true, true, false)
    private val selection = RecordingNodeSelectionPolicy.Selection(node,
        mapOf("resource_id" to "demo:id/title", "legacy_node" to true))

    @Test fun readsCurrentValueWithoutTrimmingOrInterpretingPlus() = runBlocking {
        val step = requireNotNull(RecordingNodeVariableStepFactory.create(selection, "title", "text"))
        var forwarded: Any? = null
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean { forwarded = step.arguments["text"]; return true }
            override fun lastExecutionSucceeded() = true
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String> {
                assertEquals(true, locator["require_non_sensitive"])
                return mapOf("text" to "  A + B  ")
            }
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        val useValue = TestStep(toolName = "phone_input_text", arguments = mapOf("text" to "\${title}"))
        assertTrue(ReplayRuntimeInterpreter(listOf(step, useValue)).run(hooks).completed)
        assertEquals("  A + B  ", forwarded)
    }

    @Test fun rejectsInvalidNamesMissingFieldsAndSensitiveNodes() {
        assertNull(RecordingNodeVariableStepFactory.create(selection, "1bad", "text"))
        assertNull(RecordingNodeVariableStepFactory.create(selection, "x".repeat(65), "text"))
        assertNull(RecordingNodeVariableStepFactory.create(selection, "valid", "description"))
        assertNull(RecordingNodeVariableStepFactory.create(selection.copy(node = node.copy(sensitive = true)), "valid", "text"))
    }

    @Test fun unguardedNodeVariableFailsBeforeReadingNode() = runBlocking {
        val step = requireNotNull(RecordingNodeVariableStepFactory.create(selection, "title", "text"))
            .let { it.copy(arguments = it.arguments + ("locator" to selection.locator)) }
        var read = false
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep) = false
            override fun lastExecutionSucceeded() = false
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String> { read = true; return emptyMap() }
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        assertFalse(ReplayRuntimeInterpreter(listOf(step)).run(hooks).completed)
        assertFalse(read)
    }
}
