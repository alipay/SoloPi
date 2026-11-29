package com.alipay.pi.ui.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftArgumentSummaryTest {
    @Test fun longValuesAndImagesAreSummarizedWithoutChangingArguments() {
        val input = "a".repeat(4000)
        val image = "b".repeat(8000)
        val arguments = linkedMapOf<String, Any?>("text" to input, "template_base64" to image)
        repeat(10) { arguments["field$it"] = it }
        val summary = draftArgumentSummary(arguments)
        assertTrue(summary.contains("text=${"a".repeat(256)}…"))
        assertTrue(summary.contains("template_base64=<image 8000 chars>"))
        assertFalse(summary.contains("b".repeat(100)))
        assertFalse(summary.contains("field9"))
        assertTrue(summary.endsWith(", …"))
        assertEquals(input, arguments["text"])
        assertEquals(image, arguments["template_base64"])
    }
}
