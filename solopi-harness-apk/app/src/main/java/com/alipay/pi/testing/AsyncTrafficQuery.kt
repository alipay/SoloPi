package com.alipay.pi.testing

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One bounded background usage query; a late result is associated with its original UID and time. */
internal class AsyncTrafficQuery<T> {
    sealed class Result<out T> {
        data object Pending : Result<Nothing>()
        data class Ready<T>(val sampledAtMs: Long, val value: T?) : Result<T>()
    }

    private companion object {
        val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
            { runnable -> Thread(runnable, "uid-usage-query").apply { isDaemon = true } })
    }
    private var pending: Future<T?>? = null
    private var pendingUid: Int? = null
    private var pendingTime = 0L

    @Synchronized fun poll(uid: Int, nowMs: Long, query: () -> T?): Result<T> {
        if (pendingUid != null && pendingUid != uid) cancel()
        val current = pending
        if (current != null) {
            if (!current.isDone) return Result.Pending
            val value = try { current.get() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); null } catch (_: Exception) { null }
            val sampledAt = pendingTime
            pending = null
            pendingUid = null
            return Result.Ready(sampledAt, value)
        }
        return try {
            pending = executor.submit<T?> { query() }
            pendingUid = uid
            pendingTime = nowMs
            Result.Pending
        } catch (_: RejectedExecutionException) { Result.Ready(nowMs, null) }
    }

    @Synchronized fun cancel() {
        pending?.cancel(true)
        pending = null
        pendingUid = null
        executor.purge()
    }
}
