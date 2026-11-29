package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class LegacyHistoryFormatTest {
    @Test fun recognizesOriginalPerformanceNames() {
        listOf("performance-session_1", "20230101000000_20230101000100",
            "01月02日03:04:05-01月02日03:05:06", "01-02 03:04:05_01-02 03:05:06")
            .forEach { assertTrue(it, LegacyHistoryFormat.isPerformanceFolder(it)) }
        assertFalse(LegacyHistoryFormat.isPerformanceFolder("../performance-test"))
        assertFalse(LegacyHistoryFormat.isPerformanceFolder("performance-"))
        assertEquals(LegacyHistoryFormat.PerformanceFile("cpu", "app", 123, 456),
            LegacyHistoryFormat.performanceFile("cpu_app_0123456789abcdef_123_456.csv"))
        assertEquals(LegacyHistoryFormat.PerformanceFile("cpu", "app", 123, 456),
            LegacyHistoryFormat.performanceFile("cpu_app_123_456.csv"))
        assertNull(LegacyHistoryFormat.performanceFile("../cpu_app_123_456.csv"))
        assertNull(LegacyHistoryFormat.performanceFile("cpu_app_999999999999999999999999_456.csv"))
    }

    @Test fun sourceIdsUseKindAndFolderName() {
        assertEquals("replay-20190a3bb59625a53a950943d5dba0bc20e8b9aa01416b998f2db686efa4d28a",
            LegacyHistoryFormat.id("replay", "sample"))
        assertNotEquals(LegacyHistoryFormat.id("replay", "sample"), LegacyHistoryFormat.id("performance", "sample"))
        assertThrows(IllegalArgumentException::class.java) { LegacyHistoryFormat.id("replay", "..") }
        assertThrows(IllegalArgumentException::class.java) { LegacyHistoryFormat.id("other", "sample") }
    }
}
