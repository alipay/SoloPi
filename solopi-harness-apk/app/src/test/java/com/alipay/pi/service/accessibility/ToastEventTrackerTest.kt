package com.alipay.pi.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToastEventTrackerTest {
    @Test
    fun matchesTextModesAndPackage() {
        var now = 10_000L
        val tracker = ToastEventTracker { now }
        tracker.record("保存成功：订单 42", "com.example.target")

        assertEquals(
            "保存成功：订单 42",
            tracker.latestMatching("保存成功", ToastMatchMode.CONTAINS, "com.example.target", 9_000L)?.text
        )
        assertTrue(ToastEventTracker.matches("abc-42", "abc-\\d+", ToastMatchMode.REGEX))
        assertNull(tracker.latestMatching("保存成功", ToastMatchMode.CONTAINS, "com.other", 9_000L))
    }

    @Test
    fun supportsLegacyNumericComparisons() {
        assertTrue(ToastEventTracker.matches("10.5", "10", ToastMatchMode.GREATER_THAN))
        assertTrue(ToastEventTracker.matches("10.0009", "10", ToastMatchMode.NUMERIC_EQUAL))
        assertTrue(ToastEventTracker.matches("9", "10", ToastMatchMode.LESS_OR_EQUAL))
    }

    @Test
    fun expiresOldObservationsAndHonorsSinceBoundary() {
        var now = 1_000L
        val tracker = ToastEventTracker { now }
        tracker.record("old", "com.example")
        now = 2_000L
        tracker.record("new", "com.example")

        assertNull(tracker.latestMatching("old", ToastMatchMode.EXACT, null, 1_001L))
        now = 32_001L
        assertNull(tracker.latestMatching("new", ToastMatchMode.EXACT, null, 0L))
    }
}
