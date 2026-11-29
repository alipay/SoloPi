package com.alipay.pi.testing

/** Orders a batch plan's input submissions, cancellation, and terminal reply. */
internal class BatchGestureSubmissionGate(private val releaseInput: () -> Boolean) {
    @Volatile var cancelled: Boolean = false
        private set

    @Synchronized fun submit(action: () -> Boolean): Boolean = !cancelled && action()

    @Synchronized fun cancel(): Boolean {
        cancelled = true
        return release()
    }

    @Synchronized fun release(): Boolean = runCatching { releaseInput() }.getOrDefault(false)

    @Synchronized fun finish(done: Boolean, emit: (String) -> Unit) {
        val released = release()
        emit(if (done && released && !cancelled) "DONE" else if (released) "ERROR released" else "ERROR unconfirmed")
    }
}
