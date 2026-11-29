package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameDifferenceDetectorTest {
    @Test fun acceptsSourceProtocolSubPercentThresholdAndRejectsNonFiniteValues() {
        val samples = listOf(
            FrameDifferenceSample(50, 0.03, 0.03),
            FrameDifferenceSample(100, 0.03, 0.0),
            FrameDifferenceSample(150, 0.03, 0.0)
        )
        val result = FrameDifferenceDetector.detect(samples, 0.01, 2)
        assertEquals(50L, result.firstChangeOffsetMs)
        assertEquals(150L, result.settledOffsetMs)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            FrameDifferenceDetector.detect(samples, Double.NaN, 2)
        }
    }

    @Test
    fun noThresholdCrossingIsInconclusive() {
        val result = FrameDifferenceDetector.detect(
            samples = listOf(
                sample(100, baseline = 0.2, previous = 0.2),
                sample(150, baseline = 1.9, previous = 0.3)
            ),
            differenceThresholdPercent = 2.0,
            stableFrameCount = 2
        )

        assertNull(result.firstChangeOffsetMs)
        assertNull(result.settledOffsetMs)
        assertEquals("no_visual_change", result.reason)
    }

    @Test
    fun reportsFirstChangeAndConsecutiveStableCompletion() {
        val result = FrameDifferenceDetector.detect(
            samples = listOf(
                sample(100, baseline = 0.5, previous = 0.5),
                sample(150, baseline = 8.0, previous = 8.0),
                sample(200, baseline = 9.0, previous = 3.0),
                sample(250, baseline = 9.1, previous = 0.8),
                sample(300, baseline = 9.1, previous = 0.4),
                sample(350, baseline = 9.0, previous = 0.3)
            ),
            differenceThresholdPercent = 2.0,
            stableFrameCount = 3
        )

        assertEquals(150L, result.firstChangeOffsetMs)
        assertEquals(350L, result.settledOffsetMs)
        assertNull(result.reason)
    }

    @Test
    fun unstableTailPreservesResponseButNotCompletion() {
        val result = FrameDifferenceDetector.detect(
            samples = listOf(
                sample(100, baseline = 4.0, previous = 4.0),
                sample(150, baseline = 6.0, previous = 3.0),
                sample(200, baseline = 7.0, previous = 0.4),
                sample(250, baseline = 8.0, previous = 2.0),
                sample(300, baseline = 8.1, previous = 0.2)
            ),
            differenceThresholdPercent = 2.0,
            stableFrameCount = 2
        )

        assertEquals(100L, result.firstChangeOffsetMs)
        assertNull(result.settledOffsetMs)
        assertEquals("no_stable_completion", result.reason)
    }

    private fun sample(offset: Long, baseline: Double, previous: Double) = FrameDifferenceSample(
        offsetMs = offset,
        baselineDifferencePercent = baseline,
        previousDifferencePercent = previous
    )
}

