package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class SecondaryPostActionObservationTest {
    private fun result(content: String, error: Boolean = false) = ToolResult("call", content, error)

    @Test fun onlySuccessfulOpenAndClickTriggerObservation() {
        val success = result("""{"success":true}""")
        assertTrue(shouldObserveSecondaryAction("phone_open_app", success))
        assertTrue(shouldObserveSecondaryAction("phone_click", success))
        assertFalse(shouldObserveSecondaryAction("phone_swipe", success))
        assertFalse(shouldObserveSecondaryAction("phone_click", result("""{"success":true,"clicked":false}""")))
        assertFalse(shouldObserveSecondaryAction("phone_click", result("""{"success":false}""")))
        assertFalse(shouldObserveSecondaryAction("phone_click", result("""{"success":true}""", true)))
        assertFalse(shouldObserveSecondaryAction("phone_click", result("invalid")))
    }

    @Test fun preservesActionAndReturnsObservationCoordinatesAndToken() {
        val action = result("""{"success":true,"method":"accessibility"}""")
        val observation = result("""{"success":true,"observation_id":"token","coordinate_space":"screen_pixels","lines":[{"text":"target","bounds":[1,2,3,4]}]}""")
        val combined = attachSecondaryObservation(action, observation)
        val json = JsonParser.parseString(combined.content).asJsonObject
        assertTrue(json["success"].asBoolean)
        assertEquals("accessibility", json["method"].asString)
        val ocr = json["post_action_observation"].asJsonObject
        assertEquals("token", ocr["observation_id"].asString)
        assertEquals(3, ocr["lines"].asJsonArray[0].asJsonObject["bounds"].asJsonArray[2].asInt)
        assertFalse(combined.isError)
    }

    @Test fun ocrFailureDoesNotChangeActionResult() {
        val action = result("""{"success":true,"method":"accessibility"}""")
        val combined = attachSecondaryObservation(action, secondaryObservationFailure("call", "OCR timed out"))
        val json = JsonParser.parseString(combined.content).asJsonObject
        assertTrue(json["success"].asBoolean)
        assertFalse(json["post_action_observation"].asJsonObject["success"].asBoolean)
        assertEquals("OCR timed out", json["post_action_observation"].asJsonObject["message"].asString)
        assertFalse(combined.isError)
    }
}
