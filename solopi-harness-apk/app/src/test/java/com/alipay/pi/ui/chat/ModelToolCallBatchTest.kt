package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelToolCallBatchTest {
    @Test
    fun validatesCompleteCallsInIndexOrder() {
        val batch = ModelToolCallBatch()
        batch.append(StreamEvent.ToolCallDelta(1, "second", "lookup", "{}"))
        batch.append(StreamEvent.ToolCallDelta(0, "first", "lookup", "{\"query\":"))
        batch.append(StreamEvent.ToolCallDelta(0, null, null, "\"世界\"}"))
        val calls = batch.validate("tool_calls")
        assertEquals(listOf("first", "second"), calls.map { it.call.id })
        assertEquals("世界", calls[0].call.arguments.get("query").asString)
        assertEquals("{\"query\":\"世界\"}", calls[0].message.function.arguments)
    }

    @Test
    fun rejectsTruncationAndMissingToolCompletionEvenWhenJsonIsValid() {
        listOf(null, "length", "stop", "content_filter", "unknown").forEach { reason ->
            val batch = ModelToolCallBatch()
            batch.append(StreamEvent.ToolCallDelta(0, "id", "lookup", "{}"))
            assertThrows(IOException::class.java) { batch.validate(reason) }
        }
    }

    @Test
    fun anyInvalidCallRejectsTheWholeBatch() {
        listOf("{", "[]", "null", "", "{} {}", "{unquoted:true}", "{\"text\":\"unterminated}").forEach { invalid ->
            val batch = ModelToolCallBatch()
            batch.append(StreamEvent.ToolCallDelta(0, "valid", "lookup", "{}"))
            batch.append(StreamEvent.ToolCallDelta(1, "invalid", "lookup", invalid))
            var dispatched = 0
            assertThrows(IOException::class.java) {
                batch.validate("tool_calls").forEach { dispatched++ }
            }
            assertEquals(0, dispatched)
        }
    }

    @Test
    fun rejectsBlankDuplicateAndChangingIdentities() {
        listOf("" to "lookup", "id" to "").forEach { (id, name) ->
            val batch = ModelToolCallBatch()
            batch.append(StreamEvent.ToolCallDelta(0, id, name, "{}"))
            assertThrows(IOException::class.java) { batch.validate("tool_calls") }
        }
        val duplicate = ModelToolCallBatch()
        duplicate.append(StreamEvent.ToolCallDelta(0, "same", "lookup", "{}"))
        duplicate.append(StreamEvent.ToolCallDelta(1, "same", "lookup", "{}"))
        assertThrows(IOException::class.java) { duplicate.validate("tool_calls") }
        val changed = ModelToolCallBatch()
        changed.append(StreamEvent.ToolCallDelta(0, "old", "lookup", "{}"))
        assertThrows(IOException::class.java) { changed.append(StreamEvent.ToolCallDelta(0, "new", null, null)) }
        assertThrows(IOException::class.java) { changed.append(StreamEvent.ToolCallDelta(0, null, "other", null)) }
        assertThrows(IOException::class.java) { ModelToolCallBatch().append(StreamEvent.ToolCallDelta(-1, "id", "lookup", "{}")) }
    }

    @Test
    fun failedPlaceholderOrPartialTextIsRemovedWithoutChangingOtherHistory() {
        val user = ChatMessage("user", "question", timestamp = 1)
        val earlier = ChatMessage("assistant", "earlier complete reply", timestamp = 2)
        listOf("", "partial text").forEach { partial ->
            val placeholder = ChatMessage("assistant", partial, timestamp = 3)
            val newer = ChatMessage("user", "next question", timestamp = 4)
            val messages = listOf(user, earlier, placeholder, newer)
            assertEquals(listOf(user, earlier, newer), discardModelPlaceholder(messages, 2, 3))
            assertEquals(4, messages.size)
        }
    }

    @Test
    fun cleanupPreservesCommittedCallsAndDifferentConversations() {
        val completed = ChatMessage("assistant", "", timestamp = 3, toolCalls = listOf(
            OpenAIToolCallMsg("id", function = OpenAIFunctionCall("lookup", "{}"))
        ))
        val messages = listOf(completed)
        assertEquals(messages, discardModelPlaceholder(messages, 0, 3))
        assertEquals(messages, discardModelPlaceholder(messages, 0, 99))
        assertEquals(messages, discardModelPlaceholder(messages, 5, 3))
        val user = listOf(ChatMessage("user", "question", timestamp = 3))
        assertEquals(user, discardModelPlaceholder(user, 0, 3))
    }
}
