package com.alipay.pi.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalReplayParametersTest {
    @Test
    fun parsesPrimitiveValuesAndCanonicalizesToStrings() {
        val parsed = GlobalReplayParameters.parse("""{"env":"prod","retry":2,"enabled":true}""")

        assertTrue(parsed.isSuccess)
        assertEquals(mapOf("env" to "prod", "retry" to "2", "enabled" to "true"), parsed.parameters)
        assertEquals(
            """{"env":"prod","retry":"2","enabled":"true"}""",
            GlobalReplayParameters.serialize(parsed.parameters)
        )
    }

    @Test
    fun rejectsInvalidNamesNestedValuesAndOversizedValues() {
        assertFalse(GlobalReplayParameters.parse("""{"bad-key":"value"}""").isSuccess)
        assertFalse(GlobalReplayParameters.parse("""{"valid":{"nested":true}}""").isSuccess)
        assertFalse(
            GlobalReplayParameters.parse(
                """{"valid":"${"x".repeat(GlobalReplayParameters.MAX_VALUE_CHARS + 1)}"}"""
            ).isSuccess
        )
    }

    @Test
    fun blankInputRepresentsEmptyParameters() {
        val parsed = GlobalReplayParameters.parse("")

        assertTrue(parsed.isSuccess)
        assertTrue(parsed.parameters.isEmpty())
        assertEquals("{}", GlobalReplayParameters.canonicalizeOrNull(""))
    }
}
