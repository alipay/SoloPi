package com.alipay.pi.data.model

data class ScreenRecordingConfig(
    val name: String = "屏幕录制",
    val maxDimension: Int = 1080,
    val frameRate: Int = 30,
    val bitrateMbps: Int = 8,
    val maxDurationSeconds: Int = 300,
    val differenceThresholdPercent: Double = 2.0,
    val outputWidth: Int? = null,
    val outputHeight: Int? = null,
    val bitrateKbps: Int? = null,
    val manualResponseTarget: String? = null,
    val coldStartTarget: String? = null,
    val encoderName: String? = null
) {
    fun validated(): ScreenRecordingConfig {
        val target = manualResponseTarget ?: coldStartTarget
        require(target == null || PACKAGE_NAME.matches(target)) { "Invalid recording target" }
        require(manualResponseTarget == null || coldStartTarget == null) { "Choose one response measurement mode" }
        require(name.trim().length in 1..120) { "Recording name must contain 1-120 characters" }
        require(maxDimension in 480..2160) { "maxDimension must be between 480 and 2160" }
        val exact = outputWidth != null || outputHeight != null
        if (exact) {
            require(outputWidth != null && outputHeight != null && bitrateKbps != null) { "Exact recording parameters must be complete" }
            require(outputWidth in 128..4096 && outputHeight in 128..4096 && outputWidth % 2 == 0 && outputHeight % 2 == 0) { "Recording dimensions must be even and between 128 and 4096" }
        }
        require(bitrateKbps == null || bitrateKbps in 100..50_000) { "bitrateKbps must be between 100 and 50000" }
        require(frameRate in if (bitrateKbps != null) 1..120 else 10..60) { "frameRate is outside the supported range" }
        require(bitrateMbps in 1..40) { "bitrateMbps must be between 1 and 40" }
        require(maxDurationSeconds in if (exact) 1..3600 else 1..1800) { "maxDurationSeconds is outside the supported range" }
        require(differenceThresholdPercent in 0.05..100.0) {
            "differenceThresholdPercent must be between 0.05 and 100"
        }
        require(encoderName == null || (encoderName.length in 1..256 && encoderName.none(Char::isISOControl))) {
            "Invalid H.264 encoder name"
        }
        return copy(name = name.trim())
    }

    private companion object {
        val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}

enum class ScreenRecordingStatus {
    PENDING_PERMISSION,
    STARTING,
    RECORDING,
    COMPLETED,
    CANCELLED,
    FAILED,
    INTERRUPTED
}

enum class ScreenRecordingAnalysisOutcome {
    COMPLETED,
    INCONCLUSIVE
}

data class ScreenRecordingAnalysis(
    val outcome: ScreenRecordingAnalysisOutcome,
    val actionOffsetMs: Long,
    val firstChangeOffsetMs: Long?,
    val settledOffsetMs: Long?,
    val firstResponseTimeMs: Long?,
    val settledResponseTimeMs: Long?,
    val analyzedUntilMs: Long,
    val sampleIntervalMs: Long,
    val sampledFrames: Int,
    val differenceThresholdPercent: Double,
    val stableFrameCount: Int,
    val reason: String? = null,
    val analyzedAtMs: Long = System.currentTimeMillis()
)

data class ScreenRecordingSession(
    val id: String,
    val config: ScreenRecordingConfig,
    val status: ScreenRecordingStatus = ScreenRecordingStatus.PENDING_PERMISSION,
    val createdAtMs: Long = System.currentTimeMillis(),
    val startedAtMs: Long? = null,
    val startedElapsedRealtimeMs: Long? = null,
    val actionOffsetMs: Long? = null,
    val endedAtMs: Long? = null,
    val durationMs: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val videoPath: String? = null,
    val videoSizeBytes: Long? = null,
    val videoSha256: String? = null,
    val analysis: ScreenRecordingAnalysis? = null,
    val stopReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

