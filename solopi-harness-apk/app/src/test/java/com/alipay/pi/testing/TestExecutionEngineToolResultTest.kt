package com.alipay.pi.testing

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TestExecutionEngineToolResultTest {
    @org.junit.Test fun quotaFailureRetainsNamedScreenshotWithoutImagePayload() {
        val step = com.alipay.pi.data.model.TestStep(id = "shot", toolName = "phone_screenshot",
            arguments = mapOf("legacy_screenshot_name" to "fixture"))
        val result = TestExecutionEngine.namedScreenshotQuotaResult(step,
            """{"message":"data:image/png;base64,secret","legacy_screenshot_output":"content://media/1"}""", "quota")
        org.junit.Assert.assertEquals("failed", result.status)
        org.junit.Assert.assertEquals(true, result.toolSucceeded)
        org.junit.Assert.assertEquals(false, result.retryable)
        org.junit.Assert.assertEquals("quota", result.error)
        org.junit.Assert.assertEquals("""{"legacy_screenshot_output":"content://media/1"}""", result.observed)
        val restored = com.google.gson.Gson().fromJson(com.google.gson.Gson().toJson(result),
            com.alipay.pi.data.model.TestStepResult::class.java)
        org.junit.Assert.assertEquals(result.observed, restored.observed)
        org.junit.Assert.assertEquals(false, restored.retryable)
        org.junit.Assert.assertEquals(true, restored.toolSucceeded)
    }
    @org.junit.Test fun cancelledNamedScreenshotIsUnconfirmedAndNotRetryable() {
        val step = com.alipay.pi.data.model.TestStep(id = "shot", toolName = "phone_screenshot",
            arguments = mapOf("legacy_screenshot_name" to "fixture"))
        val result = requireNotNull(TestExecutionEngine.cancelledNamedScreenshotResult(step, 42))
        org.junit.Assert.assertEquals("shot", result.stepId)
        org.junit.Assert.assertEquals("failed", result.status)
        org.junit.Assert.assertEquals(false, result.retryable)
        org.junit.Assert.assertEquals(42L, result.durationMs)
        org.junit.Assert.assertTrue(requireNotNull(result.error).contains("unconfirmed"))
        org.junit.Assert.assertNull(TestExecutionEngine.cancelledNamedScreenshotResult(step.copy(arguments = emptyMap()), 0))
        org.junit.Assert.assertNull(TestExecutionEngine.cancelledNamedScreenshotResult(step.copy(toolName = "phone_wait"), 0))
    }
    @org.junit.Test fun namedScreenshotObservationExcludesImageData() {
        val observed = TestExecutionEngine.legacyScreenshotObservation(
            """{"success":true,"message":"data:image/png;base64,secret","legacy_screenshot_output":"content://media/1"}"""
        )
        org.junit.Assert.assertEquals("""{"legacy_screenshot_output":"content://media/1"}""", observed)
        org.junit.Assert.assertNull(TestExecutionEngine.legacyScreenshotObservation("{}"))
    }

    @Test
    fun structuredSuccessFalseFailsReplayStep() {
        val result = ToolResult("id", """{"success":false,"message":"element missing"}""")
        assertEquals("element missing", TestExecutionEngine.toolFailureMessage(result))
    }

    @Test
    fun structuredSuccessAndPlainNonErrorRemainSuccessful() {
        assertNull(TestExecutionEngine.toolFailureMessage(ToolResult("id", """{"success":true}""")))
        assertNull(TestExecutionEngine.toolFailureMessage(ToolResult("id", "plain output")))
    }

    @Test
    fun explicitToolErrorAlwaysFails() {
        assertEquals("blocked", TestExecutionEngine.toolFailureMessage(ToolResult("id", "blocked", isError = true)))
    }

    @Test
    fun inputCanExplicitlyProhibitReplayRetry() {
        assertFalse(TestExecutionEngine.isToolRetryable(ToolResult("id", """{"success":false,"retryable":false}""")))
        assertTrue(TestExecutionEngine.isToolRetryable(ToolResult("id", """{"success":false}""")))
        assertTrue(TestExecutionEngine.isToolRetryable(ToolResult("id", "plain failure", isError = true)))
    }

    @Test
    fun retryObservationPreservesGeneratedArtifactMetadata() {
        val observed = TestExecutionEngine.annotateRetryObservation(
            """{"file_path":"/tmp/code.png","sha256":"abc"}""",
            attempt = 2,
            attempts = 3
        )

        val json = JsonParser.parseString(observed).asJsonObject
        assertEquals("/tmp/code.png", json.get("file_path").asString)
        assertEquals("abc", json.get("sha256").asString)
        assertEquals(2, json.getAsJsonObject("retry").get("passed_on_attempt").asInt)
        assertEquals(3, json.getAsJsonObject("retry").get("attempts_allowed").asInt)
    }
}
