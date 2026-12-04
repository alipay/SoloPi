package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTurnPresentationTest {
    @Test
    fun switchingConversationsCannotReuseThePreviousTranscript() {
        val previous = ChatTimeline(listOf(ChatMessage("assistant", "Long reply", 1)), conversationId = "previous")
        val next = ChatTimeline(listOf(ChatMessage("assistant", "Another reply", 2)), conversationId = "next")
        val fresh = ChatTimeline(conversationId = "fresh")

        assertEquals(previous, previous.forConversation("previous"))
        assertNull(previous.forConversation("next"))
        assertEquals(next, next.forConversation("next"))
        assertNull(next.forConversation("fresh"))
        assertTrue(requireNotNull(fresh.forConversation("fresh")).messages.isEmpty())
    }

    @Test
    fun toolCapableRoundCannotPreviewAmbiguousProseAsAReply() {
        assertFalse(canStreamReplyDraft(true, false, false, false))
        assertTrue(canStreamReplyDraft(false, false, false, false))
        assertFalse(canStreamReplyDraft(false, true, false, false))
        assertFalse(canStreamReplyDraft(false, false, true, false))
        assertFalse(canStreamReplyDraft(false, false, false, true))
    }

    @Test
    fun expandedPreviewIsBoundedByScreenWidthHeightAndMaximumSize() {
        assertEquals(176f, chatPreviewExpandedWidth(320f, 640f), 0.01f)
        assertEquals(132.75f, chatPreviewExpandedWidth(800f, 300f), 0.01f)
        assertEquals(216f, chatPreviewExpandedWidth(900f, 800f), 0.01f)
    }

    @Test
    fun proseIsVisibleBeforeItsLastChunkButIncompleteThinkingIsNot() {
        val tools = setOf("secondary_screenshot")
        assertEquals("First", draftReply("First", tools))
        assertEquals("First, **second**", draftReply("First, **second**", tools))
        assertNull(draftReply("<thi", tools))
        assertNull(draftReply("<think>Private", tools))
        assertNull(draftReply("<think>Private</think>", tools))
        assertNull(draftReply("secondary_screenshot:0<|tool_call_argument_begin|>", tools))
        assertEquals("Answer", draftReply("<think>Plan</think><think>Verify</think>Answer", tools))
    }

    @Test
    fun publicNarrationIsVisibleBeforeTheReceiptAndStaysSeparateFromTheAnswer() {
        val call = OpenAIToolCallMsg("click", function = OpenAIFunctionCall("secondary_click", "{}"))
        val user = ChatMessage("user", "Close the popup", 1)
        val narration = ChatMessage("assistant", "<think>Private.</think>I will now click.\n🔧 调用工具: secondary_click", 2, toolCalls = listOf(call))
        val screenshot = MessageAttachment("image", "/fixture/screen.jpg")
        val receipt = ChatMessage("tool", "Click blocked", 3, toolCallId = call.id, attachments = listOf(screenshot))
        val result = ChatMessage("assistant", "The popup is still open.", 4)

        val live = chatTurns(listOf(user, narration)).single()
        assertTrue(live.replies.isEmpty())
        assertEquals("I will now click.", live.progress.single().narration)
        assertEquals(ChatProgressOutcome.PENDING, chatProgressOutcome(live.progress.single().lastAction))

        val turn = chatTurns(listOf(user, narration, receipt, result)).single()
        assertEquals(listOf(result), turn.replies)
        assertEquals(live.progress.single().key, turn.progress.single().key)
        assertEquals("I will now click.", visibleChatProgress(turn.progress).single().narration)
        assertEquals(receipt, turn.progress.single().lastAction.receipt)
    }

    @Test
    fun committedReplyKeepsTheSameSlotAndDoesNotStoreThePreviewInTheTranscript() {
        val user = ChatMessage("user", "Question", 1)
        val slot = ChatMessage("assistant", "", 2)
        val live = ChatTimeline(listOf(user, slot), replyDraft = slot.copy(content = "Answer"))
        val opening = chatTurns(live.messages).single()
        assertTrue(opening.replies.isEmpty())
        val answer = slot.copy(content = "<think>Plan</think>Answer")
        val committed = live.commitReply(1, answer)
        assertNull(committed.replyDraft)
        val completed = chatTurns(committed.messages).single()
        assertEquals(opening.key, completed.key)
        assertEquals(live.replyDraft?.timestamp, completed.replies.single().timestamp)
        assertEquals(listOf(answer.copy(content = "Answer")), completed.replies)
    }

    @Test
    fun ordinaryMessagesKeepLiteralThinkTags() {
        val user = ChatMessage("user", "<think>My literal text</think>", 1)
        val reply = ChatMessage("assistant", "The syntax is <think>…</think>.", 2)
        val turn = chatTurns(listOf(user, reply)).single()
        assertEquals(user, turn.user)
        assertEquals(listOf(reply), turn.replies)
    }

    @Test
    fun oldReceiptsWithoutACallAndCallsWithoutAReceiptStayVisible() {
        val call = OpenAIToolCallMsg("observe", function = OpenAIFunctionCall("secondary_screenshot", "{}"))
        val user = ChatMessage("user", "Inspect the screen", 1)
        val orphan = ChatMessage("tool", "Old result", 2, toolName = "secondary_click")
        val narration = ChatMessage("assistant", "", 3, toolCalls = listOf(call))

        val steps = chatTurns(listOf(user, orphan, narration)).single().progress.flatMap { it.actions }
        assertNull(steps.first().receipt)
        assertEquals(orphan, steps.last().receipt)
    }

    @Test
    fun collapsedProgressShowsThreeStagesWithoutCountingCalls() {
        val steps = (1..5).map { ChatExecutionStep(it.toString(), "phone_click", null) }
        assertEquals(listOf("3", "4", "5"), visibleChatProgress(chatProgressStages(steps)).map { it.key })
    }

    @Test
    fun consecutiveScreenshotAndOcrCallsShareAStableStageWithoutLosingDetails() {
        val first = ChatExecutionStep("first", "secondary_screenshot", null, "Looking for Calculator.")
        val second = ChatExecutionStep("second", "secondary_read_screen_text",
            ChatMessage("tool", "[secondary_read_screen_text] {\"success\":false}"), "The screen changed; checking it again.")
        val click = ChatExecutionStep("click", "secondary_click",
            ChatMessage("tool", "[secondary_click] $INTERRUPTED_ACTION_RECEIPT"))
        val last = ChatExecutionStep("last", "secondary_screenshot", ChatMessage("tool", "Screen frame"))
        val stages = chatProgressStages(listOf(first, second, click, last))
        assertEquals(listOf("first", "click", "last"), stages.map { it.key })
        assertEquals(listOf(first, second), stages.first().actions)
        assertEquals("The screen changed; checking it again.", stages.first().narration)
        assertEquals(ChatProgressOutcome.BLOCKED, chatProgressOutcome(stages.first().lastAction))
        assertEquals(ChatProgressOutcome.UNCONFIRMED, chatProgressOutcome(stages[1].lastAction))
        assertEquals(ChatProgressOutcome.RETURNED, chatProgressOutcome(stages.last().lastAction))
    }
}
