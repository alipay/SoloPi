package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RawTouchTimelineTest {
    private fun sample(ms: Long, x: Int, y: Int = 0) = RawTouchTimeline.Sample(ms, x, y)

    @Test fun preservesPauseAndTurnWhileRemovingRedundantSamples() {
        val input = listOf(sample(0, 0), sample(100, 10), sample(200, 20), sample(600, 20),
            sample(700, 30), sample(800, 30, 10), sample(900, 30, 20))
        val output = RawTouchTimeline.simplify(input, 100, 100, 8, 0.01)
        assertEquals(listOf(input[0], input[2], input[3], input[4], input[6]), output)
    }

    @Test fun rejectsPathsThatCannotFitWithoutLosingRequiredDetail() {
        val input = listOf(sample(0, 0), sample(100, 10), sample(200, 0), sample(300, 10))
        assertNull(RawTouchTimeline.simplify(input, 100, 100, 3, 1.0))
        assertNull(RawTouchTimeline.simplify(listOf(sample(0, 0), sample(0, 1)), 100, 100, 4, 1.0))
        assertNull(RawTouchTimeline.simplify(listOf(sample(0, 0), sample(1, 100)), 100, 100, 4, 1.0))
    }
}
