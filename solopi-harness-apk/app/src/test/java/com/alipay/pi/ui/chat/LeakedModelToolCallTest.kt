package com.alipay.pi.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeakedModelToolCallTest {
    private val tools = setOf("phone_read_screen_text")
    private val raw = "phone_read_screen_text:1<|tool_call_argument_begin|>{}<|tool_call_end|>"

    @Test fun detectsRawHeaderForAvailableToolIncludingTruncatedOutput() {
        assertTrue(containsLeakedModelToolCall("读取屏幕：$raw", tools))
        assertTrue(containsLeakedModelToolCall("phone_read_screen_text:1<|tool_call_argument_begin|>", tools))
    }

    @Test fun ignoresQuotedExamplesAndUnknownTools() {
        for (example in listOf("`$raw`", "\"$raw\"", "“$raw”", "> $raw", "```\n$raw\n```", "~~~\n$raw\n~~~")) {
            assertFalse(example, containsLeakedModelToolCall(example, tools))
        }
        assertFalse(containsLeakedModelToolCall(raw, setOf("other")))
        assertFalse(containsLeakedModelToolCall("phone_read_screen_text is available", tools))
    }
}
