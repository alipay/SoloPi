package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTurnPresentationTest {
    @Test
    fun currentActionUsesModelTextWithoutGeneratedToolLabels() {
        val call = OpenAIToolCallMsg("observe", function = OpenAIFunctionCall("secondary_screenshot", "{}"))
        val generatedSummary = "🔧 调用工具: secondary_screenshot"
        val message = ChatMessage("assistant", "先确认当前页面。\n$generatedSummary", toolCalls = listOf(call))
        assertEquals("先确认当前页面。", currentToolNarration(message))
        assertEquals("先确认当前页面。", currentToolNarration(message.copy(content = "<think>Hidden</think>${message.content}")))
        assertNull(currentToolNarration(message.copy(content = generatedSummary)))
        assertNull(currentToolNarration(message.copy(toolCalls = null)))
    }

    @Test
    fun toolNarrationIsHiddenAndReceiptsStayWithTheirCalls() {
        val call = OpenAIToolCallMsg("click", function = OpenAIFunctionCall("secondary_click", "{}"))
        val user = ChatMessage("user", "Close the popup", 1)
        val narration = ChatMessage("assistant", "<think>Locate the popup.</think>I will now click.", 2, toolCalls = listOf(call))
        val screenshot = MessageAttachment("image", "/fixture/screen.jpg")
        val receipt = ChatMessage("tool", "Click blocked", 3, toolCallId = call.id, attachments = listOf(screenshot))
        val result = ChatMessage("assistant", "The popup is still open.", 4)

        val turn = chatTurns(listOf(user, narration, receipt, result), running = false).single()
        assertEquals(listOf(result), turn.replies)
        assertEquals(listOf("Locate the popup."), turn.reasoning)
        assertEquals(receipt, turn.steps.single().receipt)

        val activeTurn = chatTurns(listOf(user, narration, receipt, result), running = true).single()
        assertTrue(activeTurn.replies.isEmpty())
        assertEquals(receipt, activeTurn.steps.single().receipt)
    }

    @Test
    fun streamingReasoningAndFinalReplyKeepTheirOwnPresentation() {
        val user = ChatMessage("user", "Question", 1)
        val draft = ChatMessage("assistant", "<thi", 2)
        val opening = chatTurns(listOf(user, draft), running = true).single()
        assertTrue(opening.reasoning.isEmpty())
        assertTrue(opening.replies.isEmpty())

        val thinking = chatTurns(listOf(user, draft.copy(content = "<think>Plan")), running = true).single()
        assertEquals(listOf("Plan"), thinking.reasoning)
        assertTrue(thinking.replies.isEmpty())

        val answer = draft.copy(content = "<think>Plan</think><think>Verify</think>Answer")
        val completed = chatTurns(listOf(user, answer), running = false).single()
        assertEquals(opening.key, completed.key)
        assertEquals(listOf("Plan\n\nVerify"), completed.reasoning)
        assertEquals(listOf(answer.copy(content = "Answer")), completed.replies)
    }

    @Test
    fun ordinaryMessagesKeepLiteralThinkTags() {
        val user = ChatMessage("user", "<think>My literal text</think>", 1)
        val reply = ChatMessage("assistant", "The syntax is <think>…</think>.", 2)
        val turn = chatTurns(listOf(user, reply), running = false).single()
        assertEquals(user, turn.user)
        assertEquals(listOf(reply), turn.replies)
        assertTrue(turn.reasoning.isEmpty())
    }

    @Test
    fun oldReceiptsWithoutACallAndCallsWithoutAReceiptStayVisible() {
        val call = OpenAIToolCallMsg("observe", function = OpenAIFunctionCall("secondary_screenshot", "{}"))
        val user = ChatMessage("user", "Inspect the screen", 1)
        val orphan = ChatMessage("tool", "Old result", 2, toolName = "secondary_click")
        val narration = ChatMessage("assistant", "", 3, toolCalls = listOf(call))

        val steps = chatTurns(listOf(user, orphan, narration), running = false).single().steps
        assertNull(steps.first().receipt)
        assertEquals(orphan, steps.last().receipt)
    }
}
