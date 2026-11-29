package com.alipay.pi.testing

import com.alipay.pi.data.model.ScreenRecordingConfig

/** Parses old recording parameters only after any replay variables have been resolved. */
internal object LegacyScreenRecordingOptions {
    fun parse(values: Map<String, String>): ScreenRecordingConfig {
        val resolution = values["resolution"]?.let { Regex("^(\\d{1,4})[xX](\\d{1,4})$").matchEntire(it) }
            ?: throw IllegalArgumentException("Invalid legacy resolution")
        val frameRate = values["INTENT_FRAME_RATE"]?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy frame rate")
        val bitrate = values["INTENT_VIDEO_BITRATE"]?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy bitrate")
        val threshold = values["INTENT_EXCEPT_DIFF"]?.toDoubleOrNull()
            ?: throw IllegalArgumentException("Invalid legacy difference threshold")
        require(threshold.isFinite()) { "Invalid legacy difference threshold" }
        return ScreenRecordingConfig(outputWidth = resolution.groupValues[1].toInt(), outputHeight = resolution.groupValues[2].toInt(),
            frameRate = frameRate, bitrateKbps = bitrate, differenceThresholdPercent = threshold).validated()
    }
}
