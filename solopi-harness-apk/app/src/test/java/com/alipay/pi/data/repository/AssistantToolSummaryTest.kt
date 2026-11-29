package com.alipay.pi.data.repository

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantToolSummaryTest {
    private fun call(id: String, name: String) = OpenAIToolCallMsg(id, function = OpenAIFunctionCall(name, "{}"))

    @Test fun stripsOnlyExactGeneratedSuffixForStructuredCalls() {
        val calls = listOf(call("1", "secondary_click"), call("2", "secondary_read_screen_text"))
        val text = "Observe first\n🔧 调用工具: secondary_click\n🔧 调用工具: secondary_read_screen_text"
        assertEquals("Observe first", assistantContentForApi(ChatMessage("assistant", text, toolCalls = calls)))
        assertEquals("", assistantContentForApi(ChatMessage("assistant", text.substringAfter('\n'), toolCalls = calls)))
    }

    @Test fun preservesMismatchedAndUnstructuredText() {
        val calls = listOf(call("1", "secondary_click"))
        val mismatched = "Observe\n🔧 调用工具: secondary_read_screen_text"
        assertEquals(mismatched, assistantContentForApi(ChatMessage("assistant", mismatched, toolCalls = calls)))
        assertEquals(mismatched, assistantContentForApi(ChatMessage("assistant", mismatched)))
        assertEquals(mismatched, assistantContentForApi(ChatMessage("user", mismatched, toolCalls = calls)))
        val modelText = "🔧 调用工具: secondary_click\n🔧 调用工具: secondary_click"
        assertEquals("🔧 调用工具: secondary_click", assistantContentForApi(ChatMessage("assistant", modelText, toolCalls = calls)))
    }
}
