package com.alipay.pi.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class SoloPiSettingsTest {

    @Test
    fun replayNodeHighlightDefaultsToEnabled() {
        assertTrue(SoloPiSettings().highlightReplayNode)
    }

    @Test
    fun secondaryDisplayControlDefaultsToEnabled() {
        assertTrue(SoloPiSettings().secondaryDisplayControlEnabled)
    }

    @Test
    fun secondaryDisplayPreviewDefaultsToEnabledAndCanBeDisabled() {
        assertTrue(SoloPiSettings().secondaryDisplayPreviewEnabled)
        assertFalse(SoloPiSettings(secondaryDisplayPreviewEnabled = false).normalized().secondaryDisplayPreviewEnabled)
    }

    @Test
    fun secondaryDisplayInteractiveFocusDefaultsToDisabled() {
        assertFalse(SoloPiSettings().secondaryDisplayInteractiveFocusEnabled)
        assertTrue(SoloPiSettings(secondaryDisplayInteractiveFocusEnabled = true).normalized().secondaryDisplayInteractiveFocusEnabled)
    }
    @Test
    fun normalizesEveryBoundedRuntimeSetting() {
        val normalized = SoloPiSettings(
            maxWaitTimeMs = 1,
            maxScrollFindCount = 100,
            screenshotResolution = 10_000,
            autoClearFilesDays = -50,
            adbServer = "  ",
            performanceUploadUrl = " x ",
            recordScreenUploadUrl = " y "
        ).normalized()

        assertEquals(100L, normalized.maxWaitTimeMs)
        assertEquals(20, normalized.maxScrollFindCount)
        assertEquals(2160, normalized.screenshotResolution)
        assertEquals(-1, normalized.autoClearFilesDays)
        assertEquals("localhost:5555", normalized.adbServer)
        assertEquals("x", normalized.performanceUploadUrl)
        assertEquals("y", normalized.recordScreenUploadUrl)
    }
}
