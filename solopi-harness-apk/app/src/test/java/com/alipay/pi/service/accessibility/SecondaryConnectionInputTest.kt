package com.alipay.pi.service.accessibility

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SecondaryConnectionInputTest {
    private val empty = InputSurrounding("", 0, 0, 0)

    @Test fun confirmedEmptyEditorIsWrittenOnceAndReadBack() = runBlocking {
        var current = empty
        var writes = 0
        val result = runConfirmedConnectionInput("中文测试", { true }, { current }, { text ->
            writes++
            current = InputSurrounding(text, 0, text.length, text.length)
        })
        assertEquals(SecondaryConnectionInputResult.VERIFIED, result)
        assertEquals(1, writes)
    }

    @Test fun existingOrUnverifiableDraftIsNeverOverwritten() = runBlocking {
        for (draft in listOf(null, InputSurrounding("draft", 0, 5, 5), InputSurrounding("", -2, 0, 0),
                InputSurrounding("", 0, 0, 1))) {
            var written = false
            val result = runConfirmedConnectionInput("reply", { true }, { draft }, { written = true })
            assertEquals(SecondaryConnectionInputResult.REJECTED, result)
            assertFalse(written)
        }
    }

    @Test fun focusChangeBeforeWriteRejectsWithoutWriting() = runBlocking {
        var checks = 0
        var written = false
        val result = runConfirmedConnectionInput("reply", { ++checks == 1 }, { empty }, { written = true })
        assertEquals(SecondaryConnectionInputResult.REJECTED, result)
        assertFalse(written)
    }

    @Test fun replacedConnectionIsRejectedBeforeWriteAndUncertainAfterWrite() = runBlocking {
        val captured = Any()
        var active = captured
        var reads = 0
        var writes = 0
        val before = runConfirmedConnectionInput("reply", { active === captured }, {
            reads++
            active = Any()
            empty
        }, { writes++ })
        assertEquals(SecondaryConnectionInputResult.REJECTED, before)
        assertEquals(0, writes)
        active = captured
        val after = runConfirmedConnectionInput("reply", { active === captured }, { empty }, {
            writes++
            active = Any()
        })
        assertEquals(SecondaryConnectionInputResult.UNCERTAIN, after)
        assertEquals(1, writes)
        assertTrue(reads > 0)
    }

    @Test fun focusChangeOrReadbackMismatchAfterCommitIsUncertain() = runBlocking {
        var committed = false
        val focusChanged = runConfirmedConnectionInput("reply", { !committed }, { empty }, { committed = true })
        assertEquals(SecondaryConnectionInputResult.UNCERTAIN, focusChanged)
        val mismatch = runConfirmedConnectionInput("reply", { true }, { empty }, {})
        assertEquals(SecondaryConnectionInputResult.UNCERTAIN, mismatch)
    }

    @Test fun exceptionAfterCommitDoesNotTriggerRetry() = runBlocking {
        var writes = 0
        var uncertain = 0
        val result = runConfirmedConnectionInput("reply", { true }, { empty }, {
            writes++
            error("connection failed")
        }, onUncertain = { uncertain++ })
        assertEquals(SecondaryConnectionInputResult.UNCERTAIN, result)
        assertEquals(1, writes)
        assertEquals(1, uncertain)
    }

    @Test fun preflightTimeoutRejectsWithoutCommitting() = runBlocking {
        var written = false
        val result = runConfirmedConnectionInput("reply", { true }, { delay(100); empty }, { written = true }, timeoutMillis = 10)
        assertEquals(SecondaryConnectionInputResult.REJECTED, result)
        assertFalse(written)
    }

    @Test fun timeoutAfterCommitRecordsUncertainWithoutRetry() = runBlocking {
        var writes = 0
        var uncertain = 0
        val result = runConfirmedConnectionInput("reply", { true }, { empty }, {
            writes++
            delay(100)
        }, timeoutMillis = 10, onUncertain = { uncertain++ })
        assertEquals(SecondaryConnectionInputResult.UNCERTAIN, result)
        assertEquals(1, writes)
        assertEquals(1, uncertain)
    }

    @Test fun cancellationAfterCommitRecordsUncertainAndPropagates() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var writes = 0
        var uncertain = 0
        val job = launch {
            runConfirmedConnectionInput("reply", { true }, { empty }, {
                writes++
                started.complete(Unit)
                delay(10_000)
            }, onUncertain = { uncertain++ })
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, writes)
        assertEquals(1, uncertain)
    }

    @Test fun cancellationBeforeCommitPropagatesWithoutWriting() = runBlocking {
        var written = false
        try {
            runConfirmedConnectionInput("reply", { throw CancellationException("cancel") }, { empty }, { written = true })
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
            assertFalse(written)
        }
    }

    @Test fun multilineAndBlankTextAreRejected() = runBlocking {
        for (text in listOf("", "  ", "one\ntwo", "a".repeat(2_001))) {
            var written = false
            assertEquals(SecondaryConnectionInputResult.REJECTED,
                runConfirmedConnectionInput(text, { true }, { empty }, { written = true }))
            assertFalse(written)
        }
    }

    @Test fun exactReadbackRequiresFullTextAndCollapsedCursor() {
        assertTrue(isExactEditor(InputSurrounding("reply", 0, 5, 5), "reply"))
        assertTrue(isEmptyEditor(InputSurrounding("", -1, 0, 0)))
        assertTrue(isExactEditor(InputSurrounding("reply", -1, 5, 5), "reply"))
        assertFalse(isEmptyEditor(InputSurrounding("draft", -1, 0, 0)))
        assertFalse(isExactEditor(InputSurrounding("reply", -2, 5, 5), "reply"))
        assertFalse(isExactEditor(InputSurrounding("reply", 1, 5, 5), "reply"))
        assertFalse(isExactEditor(InputSurrounding("reply", 0, 0, 5), "reply"))
        assertFalse(isExactEditor(null, "reply"))
    }
}
