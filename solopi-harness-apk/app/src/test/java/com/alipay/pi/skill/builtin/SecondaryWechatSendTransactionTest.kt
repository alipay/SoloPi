package com.alipay.pi.skill.builtin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryWechatSendTransactionTest {
    @Test fun completedGestureAndUnconfirmedResultAreDistinguishedWithoutRetry() = runBlocking {
        val stages = mutableListOf<SecondaryWechatSendStage>()
        var locked = false
        var dispatches = 0
        suspend fun attempt(): SecondaryWechatSendResult = runSecondaryWechatSend(
            review = { true }, current = { true }, claim = { if (locked) false else { locked = true; true } },
            dispatch = { dispatches++; true }, confirm = { false }, cleanup = {}, onStage = { stages += it },
        )
        assertEquals(SecondaryWechatSendResult.UNCERTAIN, attempt())
        assertEquals(listOf(SecondaryWechatSendStage.CLAIM_PERSISTED, SecondaryWechatSendStage.GESTURE_STARTED,
            SecondaryWechatSendStage.GESTURE_CALLBACK_COMPLETED, SecondaryWechatSendStage.CONFIRM_STARTED,
            SecondaryWechatSendStage.CONFIRM_NOT_PROVEN), stages)
        assertTrue(locked)
        assertEquals(SecondaryWechatSendResult.ALREADY_ATTEMPTED, attempt())
        assertEquals(SecondaryWechatSendStage.CLAIM_REJECTED, stages.last())
        assertEquals(1, dispatches)
    }

    @Test fun unconfirmedGestureAndExceptionAfterClaimStayLocked() = runBlocking {
        for (throwAfterClaim in listOf(false, true)) {
            val stages = mutableListOf<SecondaryWechatSendStage>()
            var locked = false
            var confirmed = false
            val result = runSecondaryWechatSend(
                review = { true }, current = { true }, claim = { locked = true; true },
                dispatch = { if (throwAfterClaim) error("test") else false },
                confirm = { confirmed = true; true }, cleanup = {}, onStage = { stages += it },
            )
            assertEquals(SecondaryWechatSendResult.UNCERTAIN, result)
            assertTrue(locked)
            assertFalse(confirmed)
            assertEquals(if (throwAfterClaim) SecondaryWechatSendStage.ERROR_AFTER_CLAIM
                else SecondaryWechatSendStage.GESTURE_UNCONFIRMED, stages.last())
        }
    }

    @Test fun diagnosticsFailureDoesNotAlterSendBehavior() = runBlocking {
        var dispatches = 0
        val result = runSecondaryWechatSend(
            review = { true }, current = { true }, claim = { true },
            dispatch = { dispatches++; true }, confirm = { true }, cleanup = {},
            onStage = { error("diagnostic sink failed") },
        )
        assertEquals(SecondaryWechatSendResult.CONFIRMED, result)
        assertEquals(1, dispatches)
    }

    @Test fun cancellationAfterClaimReportsStageAndKeepsLock() = runBlocking {
        val stages = mutableListOf<SecondaryWechatSendStage>()
        var locked = false
        try {
            runSecondaryWechatSend(review = { true }, current = { true }, claim = { locked = true; true },
                dispatch = { throw CancellationException("stopped") }, confirm = { true }, cleanup = {},
                onStage = { stages += it })
            throw AssertionError("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertTrue(locked)
            assertEquals(SecondaryWechatSendStage.CANCELLED_AFTER_CLAIM, stages.last())
        }
    }

    @Test fun rejectionOrChangedDraftNeverDispatchesAndAlwaysCleansUp() = runBlocking {
        for (reviewed in listOf(false, true)) {
            var sent = false
            var cleaned = false
            val result = runSecondaryWechatSend({ reviewed }, { false }, { true }, { sent = true; true }, { true }, { cleaned = true })
            assertEquals(if (reviewed) SecondaryWechatSendResult.CHANGED else SecondaryWechatSendResult.REJECTED, result)
            assertFalse(sent)
            assertTrue(cleaned)
        }
    }

    @Test fun uncertainDispatchCannotBeRepeated() = runBlocking {
        var claimed = false
        var writes = 0
        var cleanups = 0
        suspend fun run() = runSecondaryWechatSend({ true }, { true }, {
            if (claimed) false else { claimed = true; true }
        }, { writes++; false }, { error("must not confirm") }, { cleanups++ })
        assertEquals(SecondaryWechatSendResult.UNCERTAIN, run())
        assertEquals(SecondaryWechatSendResult.ALREADY_ATTEMPTED, run())
        assertEquals(1, writes)
        assertEquals(2, cleanups)
    }

    @Test fun changedConnectionAndUnconfirmedSendAreNotReportedSuccessful() = runBlocking {
        var sends = 0
        assertEquals(SecondaryWechatSendResult.CHANGED,
            runSecondaryWechatSend({ true }, { false }, { true }, { sends++; true }, { true }, {}))
        assertEquals(0, sends)
        assertEquals(SecondaryWechatSendResult.UNCERTAIN,
            runSecondaryWechatSend({ true }, { true }, { true }, { sends++; true }, { false }, {}))
        assertEquals(1, sends)
    }

    @Test fun cancellationAfterClaimStillCleansUp() = runBlocking {
        var claimed = false
        var cleaned = false
        try {
            runSecondaryWechatSend({ true }, { true }, { claimed = true; true },
                { throw CancellationException("stopped") }, { true }, { cleaned = true })
            throw AssertionError("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertTrue(claimed)
            assertTrue(cleaned)
        }
    }

    @Test fun completedSendRequiresConfirmation() = runBlocking {
        var cleaned = false
        val result = runSecondaryWechatSend({ true }, { true }, { true }, { true }, { true }, { cleaned = true })
        assertEquals(SecondaryWechatSendResult.CONFIRMED, result)
        assertTrue(cleaned)
    }
}
