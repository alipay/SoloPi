package com.alipay.pi.skill.builtin

import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.VisibleWechatRow
import com.alipay.pi.ui.chat.VisibleWechatRowsResult
import com.alipay.pi.ui.chat.VisibleWechatObservationStage
import com.alipay.pi.ui.chat.VisibleWechatCropFailure
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleWechatObservationResponseTest {
    @Test fun candidateIsExplicitlyNotAContactBindingOrSendAuthorization() {
        // An inferred row can span unrelated rows; it must never be exposed as a click target.
        val row = VisibleWechatRow("林星(青禾)", ReviewRect(100, 200, 400, 250), ReviewRect(0, 200, 1000, 1800))
        val result = visibleWechatObservationResponse("id", VisibleWechatRowsResult.Candidates(listOf(row)))
        val json = JsonParser.parseString(result.content).asJsonObject
        assertFalse(result.isError)
        assertFalse(json.get("contact_verified").asBoolean)
        assertFalse(json.get("send_authorized").asBoolean)
        assertFalse(json.has("observation_id"))
        val candidate = json.getAsJsonArray("candidates")[0].asJsonObject
        assertEquals("林星(青禾)", candidate.get("name").asString)
        assertTrue(candidate.has("title_bounds"))
        assertFalse(candidate.has("row_bounds"))
        assertEquals(setOf("name", "title_bounds"), candidate.keySet())
        assertTrue(json.get("warning").asString.contains("不是可点击行区域"))
    }

    @Test fun unavailableOrAmbiguousCannotProduceCandidates() {
        for (input in listOf(VisibleWechatRowsResult.Unavailable, VisibleWechatRowsResult.Ambiguous)) {
            val result = visibleWechatObservationResponse("id", input)
            val json = JsonParser.parseString(result.content).asJsonObject
            assertTrue(result.isError)
            assertFalse(json.get("success").asBoolean)
            assertFalse(json.has("candidates"))
        }
    }

    @Test fun unavailableResponseOnlyExposesFixedFailureStage() {
        for (stage in VisibleWechatObservationStage.entries) {
            val result = visibleWechatObservationResponse("id", VisibleWechatRowsResult.Unavailable, stage)
            val json = JsonParser.parseString(result.content).asJsonObject
            assertTrue(result.isError)
            assertEquals(stage.name.lowercase(), json.get("failure_stage").asString)
            assertFalse(json.has("candidates"))
        }
        val success = visibleWechatObservationResponse("id", VisibleWechatRowsResult.Candidates(emptyList()), VisibleWechatObservationStage.INTERNAL)
        assertFalse(JsonParser.parseString(success.content).asJsonObject.has("failure_stage"))
    }

    @Test fun cropDiagnosticsExposeOnlyKnownCategoryAndBoundedRow() {
        for (detail in VisibleWechatCropFailure.entries) {
            val result = visibleWechatObservationResponse("id", VisibleWechatRowsResult.Unavailable,
                VisibleWechatObservationStage.CROP_RESOLUTION, detail, 2)
            val json = JsonParser.parseString(result.content).asJsonObject
            assertEquals(detail.name.lowercase(), json.get("failure_detail").asString)
            assertEquals(2, json.get("failure_row").asInt)
            assertFalse(json.has("candidates"))
        }
        val wrongStage = visibleWechatObservationResponse("id", VisibleWechatRowsResult.Unavailable,
            VisibleWechatObservationStage.FULL_OCR, VisibleWechatCropFailure.EMPTY, 2)
        assertFalse(JsonParser.parseString(wrongStage.content).asJsonObject.has("failure_detail"))
        val unbounded = visibleWechatObservationResponse("id", VisibleWechatRowsResult.Unavailable,
            VisibleWechatObservationStage.CROP_RESOLUTION, VisibleWechatCropFailure.EMPTY, 13)
        assertFalse(JsonParser.parseString(unbounded.content).asJsonObject.has("failure_row"))
    }
}
