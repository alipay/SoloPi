package com.alipay.pi.service.adb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Close a resource if coroutine cancellation prevents its transfer back to the caller. */
internal suspend fun <T : Any> openOwnedResource(close: (T) -> Unit, open: suspend () -> T): T {
    var resource: T? = null
    return try {
        withContext(Dispatchers.IO) {
            val opened = open()
            resource = opened
            currentCoroutineContext().ensureActive()
            opened
        }
    } catch (failure: Throwable) {
        resource?.let { runCatching { close(it) } }
        throw failure
    }
}
