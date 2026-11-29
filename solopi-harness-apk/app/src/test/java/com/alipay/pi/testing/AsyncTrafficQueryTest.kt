package com.alipay.pi.testing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AsyncTrafficQueryTest {
    @Test fun slowResultRetainsItsUidAndQueryTimeWithoutBlockingPolling() {
        val query = AsyncTrafficQuery<String>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        try {
            assertEquals(AsyncTrafficQuery.Result.Pending, query.poll(42, 1000) {
                started.countDown()
                release.await()
                done.countDown()
                "first"
            })
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertEquals(AsyncTrafficQuery.Result.Pending, query.poll(42, 2000) { "wrong" })
            release.countDown()
            assertTrue(done.await(1, TimeUnit.SECONDS))
            var result: AsyncTrafficQuery.Result<String> = AsyncTrafficQuery.Result.Pending
            repeat(1000) {
                if (result is AsyncTrafficQuery.Result.Pending) {
                    result = query.poll(42, 3000) { "wrong" }
                    if (result is AsyncTrafficQuery.Result.Pending) Thread.sleep(1)
                }
            }
            assertEquals(AsyncTrafficQuery.Result.Ready(1000, "first"), result)
        } finally { release.countDown(); query.cancel() }
    }

    @Test fun changingUidNeverReturnsOldUidData() {
        val query = AsyncTrafficQuery<String>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            query.poll(42, 1000) { started.countDown(); release.await(); "old" }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertEquals(AsyncTrafficQuery.Result.Pending, query.poll(43, 2000) { "new" })
            release.countDown()
            var result: AsyncTrafficQuery.Result<String> = AsyncTrafficQuery.Result.Pending
            repeat(1000) {
                if (result is AsyncTrafficQuery.Result.Pending) {
                    result = query.poll(43, 3000) { "other" }
                    if (result is AsyncTrafficQuery.Result.Pending) Thread.sleep(1)
                }
            }
            assertEquals(AsyncTrafficQuery.Result.Ready(2000, "new"), result)
        } finally { release.countDown(); query.cancel() }
    }
}
