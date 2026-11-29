package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import com.alipay.pi.skill.ToolCall
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InterruptedToolCallsTest {
    private fun call(id: String) = ValidatedModelToolCall(
        OpenAIToolCallMsg(id, function = OpenAIFunctionCall("tap", "{}")),
        ToolCall(id, "tap", JsonObject())
    )

    @Test fun interruptedBatchFillsOnlyMissingResultsInCallOrder() {
        val result = interruptedToolMessages(listOf(call("one"), call("two"), call("three")), setOf("one"), 10)
        assertEquals(listOf("two", "three"), result.map { it.toolCallId })
        assertEquals(listOf(10L, 11L), result.map { it.timestamp })
        assertTrue(result.all { it.role == "tool" && it.content.contains("may have already started") })
    }

    @Test fun completedBatchNeedsNoSyntheticResult() {
        assertTrue(interruptedToolMessages(listOf(call("one")), setOf("one"), 10).isEmpty())
    }

    @Test fun followingMessageSortsAfterExistingFutureTimestamps() {
        val future = System.currentTimeMillis() + 100_000
        assertEquals(future + 1, nextMessageTimestamp(listOf(ChatMessage("user", "x", future))))
    }
}
