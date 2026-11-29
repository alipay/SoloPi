package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingAssertionStepFactoryTest {
    private val node = RecordingNodeSelectionPolicy.Node(RecordingNodeSelectionPolicy.Bounds(0, 0, 10, 10),
        "demo:id/title", "Hello", "Greeting", true, true, false)
    private val selection = RecordingNodeSelectionPolicy.Selection(node,
        mapOf("resource_id" to "demo:id/title", "legacy_node" to true, "legacy_accessibility_node" to true))

    @Test fun configuredDescriptionAssertionRunsThroughInterpreter() = runBlocking {
        val step = requireNotNull(RecordingAssertionStepFactory.create(selection, "description", "assert_accurate", "Greeting"))
        var locator: Map<String, Any?>? = null
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep) = false
            override fun lastExecutionSucceeded() = false
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locatorValue: Map<String, Any?>): Map<String, String> {
                locator = locatorValue
                return mapOf("text" to "Hello", "subtreeText" to "Hello child", "description" to "Greeting", "resourceId" to "demo:id/title")
            }
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        assertTrue(ReplayRuntimeInterpreter(listOf(step)).run(hooks).completed)
        assertEquals(selection.locator + ("require_non_sensitive" to true), locator)
        assertFalse(ReplayRuntimeInterpreter(listOf(step.copy(arguments = step.arguments + ("expected" to "Wrong")))).run(hooks).completed)
    }

    @Test fun recordedAssertionWithoutGuardFailsBeforeNodeRead() = runBlocking {
        val step = requireNotNull(RecordingAssertionStepFactory.create(selection, "text", "assert_accurate", "Hello"))
            .let { it.copy(arguments = it.arguments + ("locator" to selection.locator)) }
        var read = false
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep) = false
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String> { read = true; return emptyMap() }
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        assertFalse(ReplayRuntimeInterpreter(listOf(step)).run(hooks).completed)
        assertFalse(read)
    }

    @Test fun rejectsUnavailableOrUnsafeAssertions() {
        assertNull(RecordingAssertionStepFactory.create(selection.copy(node = node.copy(sensitive = true)), "text", "assert_accurate", "Hello"))
        assertNull(RecordingAssertionStepFactory.create(selection.copy(node = node.copy(description = null)), "description", "assert_accurate", "Greeting"))
        assertNull(RecordingAssertionStepFactory.create(selection, "text", "unknown", "Hello"))
        assertNull(RecordingAssertionStepFactory.create(selection, "text", "assert_accurate", " "))
        assertNull(RecordingAssertionStepFactory.create(selection, "text", "assert_regular", "["))
        assertNull(RecordingAssertionStepFactory.create(selection, "text", "assert_dayu", "NaN"))
        assertTrue(RecordingAssertionStepFactory.create(selection, "text", "assert_dayu", "${'$'}{limit}") != null)
    }
}
