package com.alipay.pi.service.adb

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenOwnedResourceTest {
    @Test fun cancellationDuringTransferClosesOpenedResource() = runBlocking {
        val closed = AtomicInteger()
        val job = launch {
            openOwnedResource<Unit>({ closed.incrementAndGet() }) {
                currentCoroutineContext().cancel()
            }
        }
        job.join()
        assertEquals(1, closed.get())
    }

    @Test fun successfulTransferLeavesResourceToCaller() = runBlocking {
        val closed = AtomicInteger()
        val value = openOwnedResource({ _: String -> closed.incrementAndGet() }) { "opened" }
        assertEquals("opened", value)
        assertEquals(0, closed.get())
    }

    @Test fun cancellationOnIoDispatcherClosesUntransferredResource() = runBlocking {
        val closed = AtomicInteger()
        val job = launch(Dispatchers.IO) {
            openOwnedResource<Unit>({ closed.incrementAndGet() }) {
                currentCoroutineContext().cancel()
            }
        }
        job.join()
        assertEquals(1, closed.get())
    }

    @Test fun cancellationWhileSynchronousOpenIsBlockedClosesItsLateResult() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicInteger()
        val job = launch {
            openOwnedResource<Unit>({ closed.incrementAndGet() }) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        kotlinx.coroutines.yield()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            job.cancel()
        } finally {
            release.countDown()
        }
        job.join()
        assertEquals(1, closed.get())
    }
}
