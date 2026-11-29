package com.alipay.pi.testing

data class FrameDifferenceSample(
    val offsetMs: Long,
    val baselineDifferencePercent: Double,
    val previousDifferencePercent: Double
)

data class FrameDifferenceDetection(
    val firstChangeOffsetMs: Long?,
    val settledOffsetMs: Long?,
    val reason: String?
)

object FrameDifferenceDetector {
    fun detect(
        samples: List<FrameDifferenceSample>,
        differenceThresholdPercent: Double,
        stableFrameCount: Int
    ): FrameDifferenceDetection {
        require(differenceThresholdPercent.isFinite() && differenceThresholdPercent > 0.0 && differenceThresholdPercent <= 100.0)
        require(stableFrameCount in 2..10)
        val responseIndex = samples.indexOfFirst {
            it.baselineDifferencePercent >= differenceThresholdPercent
        }
        if (responseIndex < 0) {
            return FrameDifferenceDetection(null, null, "no_visual_change")
        }

        val stabilityThreshold = maxOf(0.5, differenceThresholdPercent / 2.0)
        var stableRun = 0
        for (index in (responseIndex + 1) until samples.size) {
            if (samples[index].previousDifferencePercent <= stabilityThreshold) {
                stableRun += 1
                if (stableRun >= stableFrameCount) {
                    return FrameDifferenceDetection(
                        firstChangeOffsetMs = samples[responseIndex].offsetMs,
                        settledOffsetMs = samples[index].offsetMs,
                        reason = null
                    )
                }
            } else {
                stableRun = 0
            }
        }
        return FrameDifferenceDetection(
            firstChangeOffsetMs = samples[responseIndex].offsetMs,
            settledOffsetMs = null,
            reason = "no_stable_completion"
        )
    }
}

