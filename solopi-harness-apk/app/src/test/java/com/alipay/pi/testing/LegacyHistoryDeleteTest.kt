package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LegacyHistoryDeleteTest {
    @Test fun partialFailureStopsBeforeMetadataAndReportsCount() {
        val visited = mutableListOf<String>()
        val result = deleteLegacyEntries(listOf("a.log", "b.png", "info.json")) {
            visited.add(it)
            it != "b.png"
        }
        assertFalse(result.success)
        assertEquals(1, result.deletedFiles)
        assertEquals(listOf("a.log", "b.png"), visited)
    }

    @Test fun providerExceptionIsReportedAsPartialFailure() {
        val visited = mutableListOf<String>()
        val result = deleteLegacyEntries(listOf("a.log", "b.png", "info.json")) {
            visited.add(it)
            runCatching { if (it == "b.png") throw java.io.IOException("provider failure") else true }.getOrDefault(false)
        }
        assertFalse(result.success)
        assertEquals(1, result.deletedFiles)
        assertEquals(listOf("a.log", "b.png"), visited)
    }
}
