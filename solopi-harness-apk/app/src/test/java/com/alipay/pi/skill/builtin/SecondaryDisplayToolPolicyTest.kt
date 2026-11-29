package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolDefinition
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryDisplayToolPolicyTest {
    @Test fun secondaryTaskHidesUnsupportedToolsAndKeepsSupportedTools() {
        val names = listOf("phone_shell", "phone_force_stop_app", "phone_press_home", "phone_open_app", "secondary_open_app", "secondary_read_screen_text", "other_skill")
        val definitions = names.map { ToolDefinition(it, "", JsonObject()) }

        val visible = SecondaryDisplayToolPolicy.visibleDefinitions(definitions, secondaryDisplay = true)

        assertEquals(listOf("secondary_open_app", "secondary_read_screen_text", "other_skill"), visible.map { it.name })
        assertEquals(names, definitions.map { it.name })
        assertTrue(SecondaryDisplayToolPolicy.isUnsupported("phone_shell"))
        assertFalse(SecondaryDisplayToolPolicy.isUnsupported("phone_open_app"))
    }

    @Test fun mainDisplayKeepsRegisteredDefinitions() {
        val definitions = listOf("phone_shell", "phone_open_app", "secondary_open_app").map { ToolDefinition(it, "", JsonObject()) }

        assertEquals(definitions.take(2), SecondaryDisplayToolPolicy.visibleDefinitions(definitions, secondaryDisplay = false))
    }

    @Test fun secondaryElementLookupDoesNotAutomaticallyScroll() {
        assertFalse(SecondaryDisplayToolPolicy.allowsAutomaticElementScroll(secondaryDisplay = true))
        assertTrue(SecondaryDisplayToolPolicy.allowsAutomaticElementScroll(secondaryDisplay = false))
    }
}
