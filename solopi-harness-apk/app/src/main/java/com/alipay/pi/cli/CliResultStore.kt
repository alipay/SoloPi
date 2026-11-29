package com.alipay.pi.cli

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory store for async CLI tool execution results, keyed by request_id.
 * Long-running tools (run_test_case, execute_python, etc.) are offloaded to
 * [CliExecutionService]; this store lets the caller poll for completion via
 * `op=cli_status`.
 *
 * Entries auto-expire after 10 minutes. The store is process-scoped (@Singleton)
 * and survives across multiple CLI invocations within the same app session.
 */
@Singleton
class CliResultStore @Inject constructor() {

    companion object {
        private const val TAG = "CliResultStore"
        private const val TTL_MS = 10 * 60 * 1000L // 10 minutes
    }

    data class AsyncResult(
        val status: String, // "pending", "completed", "failed"
        val result: String? = null,
        val error: String? = null,
        val errorDetails: String? = null,
        val completedAt: Long? = null,
        val toolName: String? = null
    )

    private val results = ConcurrentHashMap<String, AsyncResult>()

    fun markPending(requestId: String, toolName: String) {
        results[requestId] = AsyncResult(status = "pending", toolName = toolName)
        Log.d(TAG, "markPending")
    }

    fun complete(requestId: String, content: String) {
        results[requestId] = AsyncResult(
            status = "completed",
            result = content,
            completedAt = System.currentTimeMillis(),
            toolName = results[requestId]?.toolName
        )
        Log.d(TAG, "complete (${content.length} chars)")
    }

    fun fail(requestId: String, error: String, errorDetails: String? = null) {
        results[requestId] = AsyncResult(
            status = "failed",
            error = error,
            errorDetails = errorDetails,
            completedAt = System.currentTimeMillis(),
            toolName = results[requestId]?.toolName
        )
        // Code security: error text may include user data; keep it out of logcat.
        Log.d(TAG, "fail")
    }

    fun get(requestId: String): AsyncResult? = results[requestId]

    /** Remove entries older than TTL. Called periodically by CliReceiver. */
    fun cleanup() {
        val cutoff = System.currentTimeMillis() - TTL_MS
        val before = results.size
        results.entries.removeIf { entry ->
            val completedAt = entry.value.completedAt
            completedAt != null && completedAt < cutoff
        }
        val removed = before - results.size
        if (removed > 0) {
            Log.d(TAG, "cleanup: removed $removed expired entries")
        }
    }
}
