package com.alipay.pi.skill.builtin

import com.alipay.pi.service.accessibility.UiTreeExtraction
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotTreeObservationTest {
    @Test fun availableTreeKeepsExistingScreenshotFields() {
        val json = JsonObject().apply {
            addProperty("success", true)
            addProperty("message", "data:image/png;base64,AA==")
            addProperty("width", 720)
            addScreenshotTreeObservation(UiTreeExtraction("Screen: 720x1280\nApp: example\n[TextView] text=\"hello\""), secondary = true)
        }
        assertEquals("data:image/png;base64,AA==", json.get("message").asString)
        assertEquals(720, json.get("width").asInt)
        assertEquals("available", json.get("ui_tree_status").asString)
        assertTrue(json.get("ui_tree").asString.contains("hello"))
        assertFalse(json.get("ui_tree_truncated").asBoolean)
    }

    @Test fun unavailableTreeDoesNotPretendToHaveContent() {
        for (tree in listOf(null, "", "No active window", "Accessibility service not running")) {
            val json = JsonObject().apply { addScreenshotTreeObservation(tree?.let { UiTreeExtraction(it) }, secondary = true) }
            assertEquals("unavailable", json.get("ui_tree_status").asString)
            assertFalse(json.has("ui_tree"))
        }
    }

    @Test fun longTreeIsBoundedWithoutSplittingSurrogate() {
        val tree = "a".repeat(7_999) + "\uD83D\uDE00" + "tail"
        val json = JsonObject().apply { addScreenshotTreeObservation(UiTreeExtraction(tree), secondary = true) }
        val output = json.get("ui_tree").asString
        assertEquals("a".repeat(7_999) + "\n[UI tree truncated]", output)
        assertTrue(json.get("ui_tree_truncated").asBoolean)
    }

    @Test fun extractorTruncationIsPropagated() {
        val json = JsonObject().apply { addScreenshotTreeObservation(UiTreeExtraction("Screen\n... [UI tree truncated]\n"), secondary = true) }
        assertTrue(json.get("ui_tree_truncated").asBoolean)
    }

    @Test fun secondaryEmptyRootDoesNotInvalidateScreenshot() {
        val tree = UiTreeExtraction("Screen: 0x0\nApp: example\n\n", emptyRootWithoutNodes = true)
        val json = JsonObject().apply {
            addProperty("success", true)
            addProperty("message", "data:image/png;base64,AA==")
            addScreenshotTreeObservation(tree, secondary = true)
        }
        assertTrue(json.get("success").asBoolean)
        assertEquals("data:image/png;base64,AA==", json.get("message").asString)
        assertEquals("unavailable", json.get("ui_tree_status").asString)
        assertFalse(json.has("ui_tree"))
    }

    @Test fun mainDisplayKeepsExistingEmptyRootBehavior() {
        val tree = UiTreeExtraction("Screen: 0x0\nApp: example\n\n", emptyRootWithoutNodes = true)
        val json = JsonObject().apply { addScreenshotTreeObservation(tree, secondary = false) }
        assertEquals("available", json.get("ui_tree_status").asString)
        assertEquals(tree.text, json.get("ui_tree").asString)
    }
}
