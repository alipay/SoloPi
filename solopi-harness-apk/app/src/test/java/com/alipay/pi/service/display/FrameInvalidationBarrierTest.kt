package com.alipay.pi.service.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameInvalidationBarrierTest {
    @Test
    fun delayedInvalidationUsesRequestTimeRatherThanExecutionTime() {
        var now = 100L
        val pending = mutableListOf<() -> Unit>()
        val barrier = FrameInvalidationBarrier(50L, { now }) { pending.add(it) }

        barrier.invalidate()
        now = 300L
        pending.removeAt(0).invoke()

        assertFalse(barrier.accepts(100L))
        assertTrue(barrier.accepts(200L))
    }

    @Test
    fun delayedOlderRequestCannotMoveBoundaryBackwards() {
        var now = 100L
        val pending = mutableListOf<() -> Unit>()
        val barrier = FrameInvalidationBarrier(50L, { now }) { pending.add(it) }

        barrier.invalidate()
        now = 200L
        barrier.invalidate()
        pending.removeAt(1).invoke()
        pending.removeAt(0).invoke()

        assertFalse(barrier.accepts(150L))
        assertFalse(barrier.accepts(200L))
        assertTrue(barrier.accepts(201L))
    }
}
