package com.alipay.pi.notificationdaily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyNotificationEventTrackerTest {
    @Test fun updatesDoNotDuplicateButNewLifetimeIsDistinct() {
        val tracker = DailyNotificationEventTracker()
        assertTrue(tracker.observe("key", "one"))
        assertFalse(tracker.observe("key", "one"))
        assertTrue(tracker.observe("key", "two"))
        assertTrue(tracker.observe("key", "one"))
        tracker.remove("key")
        assertTrue(tracker.observe("key", "one"))
    }

    @Test fun keysAndFieldsAreUnambiguous() {
        assertNotEquals(eventHash(listOf("a", "bc")), eventHash(listOf("ab", "c")))
        assertNotEquals(eventHash(listOf("key", "100", "same")), eventHash(listOf("key", "200", "same")))
        assertEquals(eventHash(listOf("key", "100", "same")), eventHash(listOf("key", "100", "same")))
    }
}
