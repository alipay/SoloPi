package com.alipay.pi.data.repository

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.LightContextConfig
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import com.alipay.pi.data.model.RunningConfig
import com.alipay.pi.data.model.ToolResultPruningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextPrunerTest {
    private val pruner = ContextPruner()

    @Test fun removesPastTurnWithAllParallelToolResultsAndKeepsLatestQuestion() {
        val system = ChatMessage("system", "System instructions")
        val latest = ChatMessage("user", "The current question")
        val messages = listOf(
            system,
            ChatMessage("user", "Past question"),
            ChatMessage("assistant", "", toolCalls = listOf(call("a"), call("b"))),
            ChatMessage("tool", "x".repeat(300), toolCallId = "a"),
            ChatMessage("tool", "y".repeat(300), toolCallId = "b"),
            latest,
        )
        val original = messages.toList()
        assertEquals(listOf(system, latest), pruner.prune(messages, RunningConfig(maxInputLength = 400)))
        assertEquals(original, messages)
    }

    @Test fun retainsRecentCompleteTurnInsteadOfFirstQuestion() {
        val messages = listOf(
            ChatMessage("system", "rules"),
            ChatMessage("user", "old".repeat(300)),
            ChatMessage("assistant", "old answer"),
            ChatMessage("user", "recent question"),
            ChatMessage("assistant", "", toolCalls = listOf(call("recent"))),
            ChatMessage("tool", "recent result", toolCallId = "recent"),
            ChatMessage("assistant", "recent answer"),
            ChatMessage("user", "latest question"),
        )
        val expected = listOf(messages.first()) + messages.drop(3)
        val budget = expected.sumOf(pruner::estimateMessageSizeBytes)
        assertEquals(expected, pruner.prune(messages, RunningConfig(maxInputLength = budget)))
    }

    @Test fun refusesOversizedCurrentRequestAndItsToolInteraction() {
        val messages = listOf(
            ChatMessage("system", "rules"),
            ChatMessage("user", "latest".repeat(80)),
            ChatMessage("assistant", "", toolCalls = listOf(call("current"))),
            ChatMessage("tool", "result", toolCallId = "current"),
        )
        val exception = assertThrows(IllegalStateException::class.java) {
            pruner.prune(messages, RunningConfig(maxInputLength = 200))
        }
        assertTrue(exception.message!!.startsWith("CONTEXT_BUDGET_EXCEEDED"))
        assertTrue(exception.message!!.contains("缩短"))
    }

    @Test fun removesOldAttachmentSoRepositoryCannotReloadItsFile() {
        val oldAttachment = MessageAttachment("image", "/private/old.jpg", fileSize = 10_000)
        val messages = listOf(
            ChatMessage("user", "old image", attachments = listOf(oldAttachment)),
            ChatMessage("assistant", "answer"),
            ChatMessage("user", "current request"),
        )
        val result = pruner.prune(messages, RunningConfig(maxInputLength = 1_000))
        assertEquals(3, result.size)
        assertNull(result.first().attachments)
        assertEquals(listOf(oldAttachment), messages.first().attachments)
    }

    @Test fun toolTruncationPreservesUnicodeHeadAndErrorTailWithinByteBudget() {
        val text = "开头😀" + "中文😀".repeat(100) + "ERROR_END"
        val message = ChatMessage("tool", text, toolCallId = "a")
        val result = pruner.prune(listOf(message), configForToolBudget(100)).single().content
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 100)
        assertTrue(result.startsWith("开头😀"))
        assertTrue(result.endsWith("ERROR_END"))
        assertTrue(result.contains("truncated"))
        assertFalse(result.contains('\uFFFD'))
        assertEquals(result, String(result.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertEquals(text, message.content)
    }

    @Test fun tinyOrNegativeToolBudgetDoesNotExceedLimitOrThrow() {
        val message = ChatMessage("tool", "中文😀".repeat(20))
        assertTrue(pruner.prune(listOf(message), configForToolBudget(3)).single().content.toByteArray().size <= 3)
        assertEquals("", pruner.prune(listOf(message), configForToolBudget(-1)).single().content)
    }

    @Test fun preservesAllSystemMessagesAndLatestUserEvenWithDuplicateContent() {
        val messages = listOf(
            ChatMessage("system", "rules"),
            ChatMessage("user", "same question"),
            ChatMessage("assistant", "x".repeat(500)),
            ChatMessage("system", "additional rules"),
            ChatMessage("user", "same question"),
        )
        assertEquals(listOf(messages[0], messages[3], messages[4]),
            pruner.prune(messages, RunningConfig(maxInputLength = 250)))
    }

    @Test fun disabledPruningLeavesMessagesIntactAndEmptyInputIsSupported() {
        val message = ChatMessage("user", "x".repeat(1_000))
        val config = RunningConfig(maxInputLength = 10, lightContextConfig = LightContextConfig(
            toolResultPruningConfig = ToolResultPruningConfig(enabled = false)))
        assertEquals(listOf(message), pruner.prune(listOf(message), config))
        assertTrue(pruner.prune(emptyList(), RunningConfig()).isEmpty())
    }

    @Test fun oversizedAttachmentMetadataCannotOverflowTheEstimate() {
        val message = ChatMessage("user", "current request", attachments = listOf(
            MessageAttachment("image", "/private/huge.jpg", fileSize = Long.MAX_VALUE)))
        assertEquals(Int.MAX_VALUE, pruner.estimateMessageSizeBytes(message))
        assertThrows(IllegalStateException::class.java) {
            pruner.prune(listOf(message), RunningConfig())
        }
    }

    @Test fun currentTurnDropsEarlierScreenshotsButKeepsLatestAndToolPairs() {
        val first = MessageAttachment("image", "/private/first.jpg", fileSize = 1_000)
        val latest = MessageAttachment("image", "/private/latest.jpg", fileSize = 1_000)
        val messages = listOf(
            ChatMessage("system", "rules"),
            ChatMessage("user", "summarize the current feed"),
            ChatMessage("assistant", "", toolCalls = listOf(call("one"), call("two"))),
            ChatMessage("tool", "first observation", toolCallId = "one", attachments = listOf(first)),
            ChatMessage("tool", "latest observation", toolCallId = "two", attachments = listOf(latest)),
        )
        val config = RunningConfig(maxInputLength = 2_200, lightContextConfig = LightContextConfig(
            toolResultPruningConfig = ToolResultPruningConfig(pruningRecentN = 4)))
        val result = pruner.prune(messages, config)
        assertEquals(messages.size, result.size)
        assertEquals(listOf("one", "two"), result[2].toolCalls!!.map { it.id })
        assertEquals(listOf("one", "two"), result.filter { it.role == "tool" }.map { it.toolCallId })
        assertNull(result[3].attachments)
        assertTrue(result[3].content.contains("screenshot omitted"))
        assertEquals(listOf(latest), result[4].attachments)
        assertEquals(listOf(first), messages[3].attachments)
        assertTrue(result.sumOf { pruner.estimateMessageSizeBytes(it).toLong() } <= config.maxInputLength)
    }

    @Test fun currentTurnCompactsOldToolTextWithoutDiscardingCurrentUserAttachment() {
        val attachment = MessageAttachment("image", "/private/user.jpg", fileSize = 50)
        val messages = listOf(
            ChatMessage("user", "summarize", attachments = listOf(attachment)),
            ChatMessage("assistant", "", toolCalls = listOf(call("a"))),
            ChatMessage("tool", "past evidence ".repeat(200), toolCallId = "a"),
            ChatMessage("assistant", "", toolCalls = listOf(call("b"))),
            ChatMessage("tool", "current observation", toolCallId = "b"),
        )
        val config = RunningConfig(maxInputLength = 1_300, lightContextConfig = LightContextConfig(
            toolResultPruningConfig = ToolResultPruningConfig(pruningRecentN = 4)))
        val result = pruner.prune(messages, config)
        assertEquals(listOf(attachment), result.first().attachments)
        assertTrue(result[2].content.contains("truncated"))
        assertEquals("current observation", result[4].content)
        assertEquals(listOf("a", "b"), result.filter { it.role == "tool" }.map { it.toolCallId })
    }

    @Test fun refusesOversizedLatestScreenshotInsteadOfSilentlyHidingIt() {
        val screenshot = MessageAttachment("image", "/private/latest.jpg", fileSize = 10_000)
        val messages = listOf(
            ChatMessage("user", "inspect screen"),
            ChatMessage("assistant", "", toolCalls = listOf(call("screen"))),
            ChatMessage("tool", "screen", toolCallId = "screen", attachments = listOf(screenshot)),
        )
        val error = assertThrows(IllegalStateException::class.java) {
            pruner.prune(messages, RunningConfig(maxInputLength = 1_000))
        }
        assertTrue(error.message!!.startsWith("CONTEXT_BUDGET_EXCEEDED"))
        assertEquals(listOf(screenshot), messages.last().attachments)
    }

    @Test fun latestScreenshotSurvivesLaterNonvisualToolsWhenOldTurnIsRemoved() {
        val screenshot = MessageAttachment("image", "/private/latest.jpg", fileSize = 250)
        val messages = listOf(
            ChatMessage("user", "old".repeat(600)),
            ChatMessage("user", "inspect screen"),
            ChatMessage("assistant", "", toolCalls = listOf(call("screen"), call("wait"))),
            ChatMessage("tool", "screen", toolCallId = "screen", attachments = listOf(screenshot)),
            ChatMessage("tool", "waited", toolCallId = "wait"),
        )
        val config = RunningConfig(maxInputLength = 1_000, lightContextConfig = LightContextConfig(
            toolResultPruningConfig = ToolResultPruningConfig(pruningRecentN = 1)))
        val result = pruner.prune(messages, config)
        assertEquals(listOf(screenshot), result.single { it.toolCallId == "screen" }.attachments)
        assertEquals(listOf("screen", "wait"), result.filter { it.role == "tool" }.map { it.toolCallId })
        assertTrue(result.none { it.content == messages.first().content })
    }

    private fun call(id: String) = OpenAIToolCallMsg(id, "function", OpenAIFunctionCall("lookup", "{}"))

    private fun configForToolBudget(bytes: Int) = RunningConfig(lightContextConfig = LightContextConfig(
        toolResultPruningConfig = ToolResultPruningConfig(pruningRecentN = 0, pruningOldMsgMaxBytes = bytes)))
}
