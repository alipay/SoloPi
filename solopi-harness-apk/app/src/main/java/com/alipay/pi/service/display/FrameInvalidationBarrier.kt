package com.alipay.pi.service.display

/** Boundary reads and updates run on the frame thread; requests may originate elsewhere. */
internal class FrameInvalidationBarrier(
    initialNanos: Long,
    private val now: () -> Long,
    private val post: (() -> Unit) -> Unit,
) {
    private var invalidAfter = initialNanos

    fun invalidate() {
        val requestedAt = now()
        post { invalidAfter = maxOf(invalidAfter, requestedAt) }
    }

    fun accepts(timestampNanos: Long): Boolean = timestampNanos > invalidAfter
}
