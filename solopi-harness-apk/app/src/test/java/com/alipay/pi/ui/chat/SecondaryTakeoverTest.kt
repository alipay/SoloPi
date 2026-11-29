package com.alipay.pi.ui.chat

import com.alipay.pi.skill.ToolResult
import com.alipay.pi.testing.TestOperationGate
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SecondaryTakeoverTest {
    @Test fun onlyAnExplicitTerminalTakeoverClauseTriggersTheLocalRequest() {
        assertTrue(requestsTakeoverAtEnd("打开微信停在会话列表，我来接管"))
        assertTrue(requestsTakeoverAtEnd("打开微信然后让我接管。"))
        assertFalse(requestsTakeoverAtEnd("打开微信，不用让我接管"))
        assertFalse(requestsTakeoverAtEnd("怎么让我接管？"))
        assertFalse(requestsTakeoverAtEnd("打开微信并解释「我来接管」"))
        assertFalse(requestsTakeoverAtEnd("让我接管，处理完继续原任务"))
    }

    private class Port : TakeoverPort {
        var moves = mutableListOf<Boolean>()
        var forgotten = false
        var result = 1
        override suspend fun pin() = true
        override suspend fun transfer(toUser: Boolean): Int { moves.add(toUser); return result }
        override suspend fun forget() { forgotten = true }
    }

    @Test fun handbackKeepsTaskSuspendedAndRejectsStaleControls() = runBlocking {
        val port = Port()
        val gate = TestOperationGate()
        val takeover = SecondaryTakeover(port, { gate.tryStartTakeover(null) })
        val run = async { takeover.request(TakeoverReason.LOGIN) }
        val waiting = withTimeout(1_000) { takeover.prompt.first { it != null } }!!
        assertFalse(run.isCompleted)
        assertNull(gate.tryStartPhoneAction())
        assertFalse(gate.tryStartRecording())
        assertFalse(gate.tryStartExecution())
        assertFalse(takeover.respond(waiting.id, TakeoverAction.RETURN))
        assertTrue(takeover.respond(waiting.id, TakeoverAction.TAKE))
        val manual = withTimeout(1_000) { takeover.prompt.first { it?.stage == TakeoverStage.USER_CONTROL } }!!
        assertFalse(run.isCompleted)
        assertFalse(takeover.respond(waiting.id, TakeoverAction.RETURN))
        assertTrue(takeover.respond(manual.id, TakeoverAction.RETURN))
        assertEquals(TakeoverResult.RESUMED, run.await())
        assertEquals(listOf(true, false), port.moves)
        assertTrue(port.forgotten)
        assertTrue(gate.tryStartRecording())
    }

    @Test fun skipTimeoutAndUncertainTransferNeverResume() = runBlocking {
        val port = Port()
        val takeover = SecondaryTakeover(port, { AutoCloseable {} })
        val skipped = async { takeover.request(TakeoverReason.DECISION) }
        val first = withTimeout(1_000) { takeover.prompt.first { it != null } }!!
        assertTrue(takeover.respond(first.id, TakeoverAction.SKIP))
        assertEquals(TakeoverResult.SKIPPED, skipped.await())
        assertTrue(port.moves.isEmpty())

        val uncertain = async { takeover.request(TakeoverReason.LOGIN) }
        val second = withTimeout(1_000) { takeover.prompt.first { it != null } }!!
        assertFalse(takeover.respond(first.id, TakeoverAction.TAKE))
        port.result = 2
        assertTrue(takeover.respond(second.id, TakeoverAction.TAKE))
        assertEquals(TakeoverResult.TRANSFER_UNCONFIRMED, uncertain.await())
        assertNull(takeover.prompt.value)

        val expired = SecondaryTakeover(Port(), { AutoCloseable {} }, timeoutMs = 25)
        assertEquals(TakeoverResult.TIMED_OUT, expired.request(TakeoverReason.LOGIN))
        assertNull(expired.prompt.value)
    }

    @Test fun cancellingDuringUserControlLeavesTaskWithUserAndReleasesGate() = runBlocking {
        val port = Port()
        val gate = TestOperationGate()
        val takeover = SecondaryTakeover(port, { gate.tryStartTakeover(null) })
        val run = async { takeover.request(TakeoverReason.OTHER) }
        assertTrue(takeover.respond(withTimeout(1_000) { takeover.prompt.first { it != null } }!!.id, TakeoverAction.TAKE))
        withTimeout(1_000) { takeover.prompt.first { it?.stage == TakeoverStage.USER_CONTROL } }
        run.cancelAndJoin()
        assertEquals(listOf(true), port.moves)
        assertFalse(port.forgotten)
        assertNull(takeover.prompt.value)
        assertTrue(gate.tryStartExecution())
    }

    @Test fun returnRejectionKeepsUserInControlAndRequiresANewButton() = runBlocking {
        val port = Port()
        val takeover = SecondaryTakeover(port, { AutoCloseable {} })
        val run = async { takeover.request(TakeoverReason.OTHER) }
        val waiting = withTimeout(1_000) { takeover.prompt.first { it?.stage == TakeoverStage.WAITING } }!!
        assertTrue(takeover.respond(waiting.id, TakeoverAction.TAKE))
        val manual = withTimeout(1_000) { takeover.prompt.first { it?.stage == TakeoverStage.USER_CONTROL } }!!
        port.result = 0
        assertTrue(takeover.respond(manual.id, TakeoverAction.RETURN))
        val retry = withTimeout(1_000) { takeover.prompt.first { it?.moveFailed == true } }!!
        assertEquals(TakeoverStage.USER_CONTROL, retry.stage)
        assertFalse(run.isCompleted)
        assertFalse(takeover.respond(manual.id, TakeoverAction.RETURN))
        port.result = 1
        assertTrue(takeover.respond(retry.id, TakeoverAction.FINISH))
        assertEquals(TakeoverResult.USER_FINISHED, run.await())
        assertEquals(listOf(true, false, false), port.moves)
    }

    @Test fun handbackRequiresFreshFullScreenshotAndUserFinishedStaysReadOnly() {
        val continuation = TakeoverContinuation()
        continuation.returned(userFinished = true)
        assertNotNull(continuation.blocked("secondary_get_ui_tree", "one", true))
        assertNotNull(continuation.blocked("secondary_screenshot", "one", false))
        continuation.observed("secondary_screenshot", ToolResult("one", "{}"))
        assertNotNull(continuation.blocked("secondary_click", "two", true))
        continuation.observed("secondary_screenshot", ToolResult("three", """{"success":true,"coordinate_space":"image_pixels","observation_id":"fresh","message":"data:image/png;base64,eA=="}"""))
        assertNull(continuation.blocked("secondary_get_ui_tree", "four", true))
        assertNotNull(continuation.blocked("secondary_click", "five", true))
        assertNotNull(continuation.blocked("run_tool_batch", "six", true))
    }
}
