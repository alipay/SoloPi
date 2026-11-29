package com.alipay.pi.service.display

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DisplayControlContextTest {
    @Test
    fun createsOnlyOnFirstUseAndReleasesOnce() = runBlocking {
        var starts = 0
        var releases = 0
        val context = DisplayControlContext {
            starts++
            Result.success(session(onRelease = { releases++ }))
        }
        assertEquals(0, starts)
        assertEquals(7, context.displayId())
        assertEquals(7, context.displayId())
        assertEquals(1, starts)
        context.close()
        context.close()
        assertEquals(1, releases)
        assertThrows(IllegalStateException::class.java) { runBlocking { context.displayId() } }
        Unit
    }

    @Test
    fun closingUnusedContextNeverCreatesSession() = runBlocking {
        var starts = 0
        val context = DisplayControlContext {
            starts++
            Result.success(session())
        }
        context.close()
        assertEquals(0, starts)
        assertThrows(IllegalStateException::class.java) { runBlocking { context.displayId() } }
        Unit
    }

    @Test
    fun deadSessionFailsWithoutRecreatingAndIsReleased() = runBlocking {
        var alive = true
        var starts = 0
        var releases = 0
        val context = DisplayControlContext {
            starts++
            Result.success(session(isAlive = { alive }, onRelease = { releases++ }))
        }
        assertEquals(7, context.displayId())
        alive = false
        assertThrows(IllegalStateException::class.java) { runBlocking { context.displayId() } }
        assertThrows(IllegalStateException::class.java) { runBlocking { context.pressKey(4) } }
        assertEquals(1, starts)
        context.close()
        assertEquals(1, releases)
    }

    @Test
    fun concurrentCallsShareCreationAndCloseWaitsForIt() = runBlocking {
        val createStarted = CompletableDeferred<Unit>()
        val allowCreation = CompletableDeferred<Unit>()
        val starts = AtomicInteger()
        val releases = AtomicInteger()
        val context = DisplayControlContext {
            starts.incrementAndGet()
            createStarted.complete(Unit)
            allowCreation.await()
            Result.success(session(onRelease = { releases.incrementAndGet() }))
        }
        coroutineScope {
            val callers = List(8) { async { context.displayId() } }
            createStarted.await()
            val close = async { context.close() }
            assertFalse(close.isCompleted)
            allowCreation.complete(Unit)
            assertEquals(List(8) { 7 }, callers.awaitAll())
            close.await()
        }
        assertEquals(1, starts.get())
        assertEquals(1, releases.get())
    }

    @Test
    fun failedCreationCanBeRetried() = runBlocking {
        var attempts = 0
        val context = DisplayControlContext {
            if (++attempts == 1) Result.failure(IllegalStateException("unavailable"))
            else Result.success(session())
        }
        assertThrows(IllegalStateException::class.java) { runBlocking { context.displayId() } }
        assertEquals(7, context.displayId())
        assertEquals(2, attempts)
        context.close()
        Unit
    }

    @Test
    fun releasedSessionRejectsFurtherActions() = runBlocking {
        var calls = 0
        val session = session(onKey = { calls++; true })
        assertTrue(session.pressKey(4))
        session.release()
        assertFalse(session.valid)
        assertFalse(session.pressKey(4))
        assertEquals(1, calls)
    }

    @Test
    fun unconfirmedReleaseRetainsSessionAndCanBeRetriedWithoutReusingIt() = runBlocking {
        var closes = 0
        var confirmations = 0
        val session = SecondaryDisplaySession(7, { true }, { true }, { 0 }, { closes++ },
            confirmRelease = { ++confirmations >= 2 })
        val context = DisplayControlContext { Result.success(session) }
        context.displayId()
        assertFalse(context.close())
        assertFalse(session.valid)
        assertFalse(session.pressKey(4))
        assertTrue(context.close())
        assertTrue(context.close())
        assertEquals(1, closes)
        assertEquals(2, confirmations)
    }

    @Test
    fun concurrentReleaseWaitsForOneCleanupAndNeverConfirmsEarly() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val continueCleanup = CompletableDeferred<Unit>()
        var closes = 0
        var confirmations = 0
        val session = SecondaryDisplaySession(7, { true }, { true }, { 0 }, {
            closes++
            entered.complete(Unit)
            continueCleanup.await()
        }, confirmRelease = { confirmations++; true })
        coroutineScope {
            val first = async { session.release() }
            entered.await()
            val second = async { session.release() }
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)
            assertFalse(session.valid)
            continueCleanup.complete(Unit)
            assertTrue(first.await())
            assertTrue(second.await())
        }
        assertEquals(1, closes)
        assertEquals(1, confirmations)
    }

    @Test
    fun failedCleanupCanBeRetriedBeforeConfirmation() = runBlocking {
        var closes = 0
        var confirmations = 0
        val session = SecondaryDisplaySession(7, { true }, { true }, { 0 }, {
            if (++closes == 1) error("cleanup unavailable")
        }, confirmRelease = { confirmations++; true })
        assertFalse(session.release())
        assertEquals(0, confirmations)
        assertTrue(session.release())
        assertEquals(2, closes)
        assertEquals(1, confirmations)
    }

    @Test
    fun waitsForTheCreatedDisplayToBeRegisteredByTheApp() = runBlocking {
        var checks = 0
        assertTrue(awaitSecondaryDisplayRegistration(7) { ++checks == 3 })
        assertEquals(3, checks)
        assertFalse(awaitSecondaryDisplayRegistration(0) { error("Default display is not eligible") })
    }

    @Test
    fun uncertainCreationRequiresHelperCompletionAndConfirmedAbsence() = runBlocking {
        var inspections = 0
        assertFalse(confirmFailedDisplayCleanup(
            release = { throw IllegalStateException() }, shutdown = {}, helperDead = { false },
            absent = { inspections++; true }))
        assertEquals(0, inspections)
        assertFalse(confirmFailedDisplayCleanup(
            release = { true }, shutdown = {}, helperDead = { false }, absent = { throw IllegalStateException() }))
        assertTrue(confirmFailedDisplayCleanup(
            release = { throw IllegalStateException() }, shutdown = {}, helperDead = { true }, absent = { true }))
        assertTrue(confirmFailedDisplayCleanup(
            release = { true }, shutdown = {}, helperDead = { false }, absent = { true }))
    }

    @Test
    fun secondaryKeyInvalidatesPriorFrameBeforeDispatch() = runBlocking {
        val events = mutableListOf<String>()
        val session = SecondaryDisplaySession(7, { true }, { events += "key"; true }, { 0 }, {},
            invalidate = { events += "invalidate" })
        val context = DisplayControlContext { Result.success(session) }
        context.displayId()

        assertTrue(context.pressKey(4))
        assertEquals(listOf("invalidate", "key"), events)
        context.close()
        Unit
    }

    @Test
    fun pasteAttemptParserRejectsInvalidOrAmbiguousHelperResponses() {
        assertEquals(SecondaryPasteAttempt(SecondaryPasteResult.UNAVAILABLE), parseSecondaryPasteAttempt(longArrayOf(0L, 0L)))
        assertEquals(SecondaryPasteAttempt(SecondaryPasteResult.SUBMITTED, 123L), parseSecondaryPasteAttempt(longArrayOf(1L, 123L)))
        assertEquals(SecondaryPasteAttempt(SecondaryPasteResult.SUBMITTED, 123L, draftVerified = true),
            parseSecondaryPasteAttempt(longArrayOf(3L, 123L)))
        listOf(null, longArrayOf(), longArrayOf(1L), longArrayOf(1L, 0L), longArrayOf(0L, 123L),
            longArrayOf(2L, 123L), longArrayOf(3L, 0L), longArrayOf(1L, 123L, 4L)).forEach {
            assertEquals(SecondaryPasteAttempt(SecondaryPasteResult.UNCERTAIN), parseSecondaryPasteAttempt(it))
        }
    }

    @Test
    fun pasteAttemptPreservesTimestampAndStopsAfterSessionRelease() = runBlocking {
        var calls = 0
        val session = SecondaryDisplaySession(7, { true }, { true }, { 0 }, {}, paste = { _, _, verifyDraft ->
            calls++
            SecondaryPasteAttempt(SecondaryPasteResult.SUBMITTED, 456L, draftVerified = verifyDraft)
        })
        val context = DisplayControlContext { Result.success(session) }
        assertEquals(7, context.displayId())
        assertEquals(SecondaryPasteAttempt(SecondaryPasteResult.SUBMITTED, 456L), context.pasteUnseen("example.app", "test"))
        assertEquals(SecondaryPasteAttempt(SecondaryPasteResult.SUBMITTED, 456L, draftVerified = true),
            context.pasteUnseen("com.tencent.mm", "test", verifyDraft = true))
        context.close()
        assertEquals(SecondaryPasteAttempt(SecondaryPasteResult.UNAVAILABLE), session.pasteUnseen("example.app", "test"))
        assertEquals(2, calls)
    }

    private fun session(
        isAlive: () -> Boolean = { true },
        onKey: suspend (Int) -> Boolean = { true },
        onRelease: suspend () -> Unit = {},
    ) = SecondaryDisplaySession(7, isAlive, onKey, { 0 }, onRelease)
}
