package com.alipay.pi.service.accessibility

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun <T : Any> awaitTimedScreenshotCallback(
    timeoutMs: Long,
    dispose: (T) -> Unit,
    request: ((T?) -> Unit) -> Unit,
): T? = withTimeoutOrNull(timeoutMs) {
    suspendCancellableCoroutine { continuation ->
        val completed = AtomicBoolean(false)
        request { value ->
            if (!completed.compareAndSet(false, true) || !continuation.isActive) {
                value?.let(dispose)
            } else {
                continuation.resume(value) { value?.let(dispose) }
            }
        }
    }
}
