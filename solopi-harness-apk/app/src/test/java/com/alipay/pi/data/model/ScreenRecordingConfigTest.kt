package com.alipay.pi.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ScreenRecordingConfigTest {
    @Test fun exactProtocolValuesArePreservedWithoutRounding() {
        val config = ScreenRecordingConfig(outputWidth = 720, outputHeight = 480, bitrateKbps = 2500,
            frameRate = 30, maxDurationSeconds = 300).validated()
        assertEquals(720, config.outputWidth)
        assertEquals(480, config.outputHeight)
        assertEquals(2500, config.bitrateKbps)
        assertEquals(3600, ScreenRecordingConfig(outputWidth = 128, outputHeight = 4096,
            bitrateKbps = 100, frameRate = 1, maxDurationSeconds = 3600).validated().maxDurationSeconds)
    }

    @Test fun partialOrInvalidExactValuesAndOldUiLimitsAreRejected() {
        listOf(
            ScreenRecordingConfig(outputWidth = 720),
            ScreenRecordingConfig(outputWidth = 721, outputHeight = 480, bitrateKbps = 2500),
            ScreenRecordingConfig(outputWidth = 720, outputHeight = 480, bitrateKbps = 50001),
            ScreenRecordingConfig(outputWidth = 720, outputHeight = 480, bitrateKbps = 2500, frameRate = 121),
            ScreenRecordingConfig(maxDurationSeconds = 1801)
        ).forEach { config -> assertThrows(IllegalArgumentException::class.java) { config.validated() } }
    }
}
