package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordinateInputDiagnosticTest {
    @Test fun baselineFailureRetainsOriginalResultAndAddsFixedStage() {
        val result = coordinateInputDiagnostic(
            ToolResult("call", "{\"success\":false,\"reason\":\"FRAME_UNAVAILABLE\"}", isError = true),
            CoordinateInputStage.BASELINE_OCR,
            OcrObservationFailure.FRAME_UNAVAILABLE,
        )
        val json = JsonParser.parseString(result.content).asJsonObject
        assertTrue(result.isError)
        assertEquals("call", result.toolCallId)
        assertFalse(json.get("success").asBoolean)
        assertEquals("FRAME_UNAVAILABLE", json.get("reason").asString)
        assertEquals("BASELINE_OCR", json.get("input_stage").asString)
        assertEquals("FRAME_UNAVAILABLE", json.get("input_reason").asString)
    }

    @Test fun screenMatchReportsSubmissionWithoutClaimingFieldVerification() {
        val result = submittedUnseenInputResult("call", UnseenTextObservation.OBSERVED_ON_SCREEN)
        val json = JsonParser.parseString(result.content).asJsonObject
        assertFalse(result.isError)
        assertTrue(json.get("success").asBoolean)
        assertTrue(json.get("action_submitted").asBoolean)
        assertFalse(json.get("field_verified").asBoolean)
        assertEquals("screen_match", json.get("verification").asString)
    }

    @Test fun submittedInputWithoutObservedTextRemainsUncertain() {
        for (observation in listOf(UnseenTextObservation.UNAVAILABLE, UnseenTextObservation.NOT_OBSERVED)) {
            val result = submittedUnseenInputResult("call", observation)
            val json = JsonParser.parseString(result.content).asJsonObject
            assertTrue(result.isError)
            assertFalse(json.get("success").asBoolean)
            assertTrue(json.get("action_submitted").asBoolean)
            assertEquals("unknown", json.get("verification").asString)
        }
    }

    @Test fun uncertainPasteDistinguishesKnownSubmission() {
        for (submitted in listOf(true, false)) {
            val result = uncertainUnseenInputResult("call", "input uncertain", submitted)
            val json = JsonParser.parseString(result.content).asJsonObject
            assertTrue(result.isError)
            assertTrue(json.get(if (submitted) "action_submitted" else "action_may_have_been_submitted").asBoolean)
            assertFalse(json.get("field_verified").asBoolean)
        }
    }
}
