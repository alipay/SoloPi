package com.alipay.pi.service.accessibility

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimedScreenshotCallbackTest {
    @Test fun completesAndDisposesDuplicate() = runBlocking {
        val disposed = mutableListOf<String>()
        val result = awaitTimedScreenshotCallback(1_000, disposed::add) { complete ->
            complete("first")
            complete("duplicate")
        }
        assertEquals("first", result)
        assertEquals(listOf("duplicate"), disposed)
    }

    @Test fun lateResultAfterTimeoutIsDisposed() = runBlocking {
        val disposed = mutableListOf<String>()
        lateinit var complete: (String?) -> Unit
        val result = awaitTimedScreenshotCallback<String>(20, disposed::add) { complete = it }
        assertNull(result)
        complete("late")
        assertEquals(listOf("late"), disposed)
    }

    @Test fun lateResultAfterCancellationIsDisposed() = runBlocking {
        val disposed = mutableListOf<String>()
        lateinit var complete: (String?) -> Unit
        val pending = async { awaitTimedScreenshotCallback<String>(1_000, disposed::add) { complete = it } }
        yield()
        pending.cancelAndJoin()
        complete("late")
        assertEquals(listOf("late"), disposed)
    }
}
