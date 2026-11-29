package com.alipay.pi.notificationdaily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime

class DailySummaryTest {
    @Test fun batchesRetainEveryNotificationInOrder() {
        val input = listOf("1234", "5678", "abc", "z")
        val result = notificationBatches(input, 8)
        assertEquals(listOf(listOf("1234", "5678"), listOf("abc", "z")), result)
        assertEquals(input, result.flatten())
    }

    @Test fun oversizedItemFailsInsteadOfDroppingContent() {
        assertThrows(Exception::class.java) { notificationBatches(listOf("12345"), 4) }
    }

    @Test fun sourceHashChangesWhenNotificationContentChanges() {
        val item = DailyNotificationEntity("key", "pkg", "App", 1L, "title", "text")
        assertEquals(notificationSourceHash(listOf(item)), notificationSourceHash(listOf(item)))
        assertNotEquals(notificationSourceHash(listOf(item)), notificationSourceHash(listOf(item.copy(text = "new"))))
    }

    @Test fun dailyTimeAndCrossDayBackfillFollowLocalClock() {
        val at = ZonedDateTime.parse("2026-11-09T22:59:00+08:00[Asia/Shanghai]")
        val yesterday = at.toLocalDate().minusDays(1)
        val settings = DailyNotificationSettings(hour = 23, minute = 0,
            enabledSinceEpochMillis = at.minusDays(1).toInstant().toEpochMilli())
        assertEquals(listOf(yesterday), dueSummaryDates(at, settings))
        assertEquals(listOf(yesterday, at.toLocalDate()), dueSummaryDates(at.plusMinutes(1), settings))
        assertEquals(listOf(yesterday, at.toLocalDate()), dueSummaryDates(at, settings.copy(hour = 22)))
    }

    @Test fun datesIncludeEmptyMissedDaysAndNeverPrecedeEnableOrRetention() {
        val at = ZonedDateTime.parse("2026-11-09T01:00:00+08:00[Asia/Shanghai]")
        val settings = DailyNotificationSettings(enabledSinceEpochMillis = at.minusDays(3).toInstant().toEpochMilli())
        assertEquals((3L downTo 1L).map { at.toLocalDate().minusDays(it) }, dueSummaryDates(at, settings))
        assertEquals(emptyList<LocalDate>(), dueSummaryDates(at, settings.copy(enabled = false)))
        assertEquals(emptyList<LocalDate>(), dueSummaryDates(at, settings.copy(enabledSinceEpochMillis = at.toInstant().toEpochMilli())))
        assertEquals(29, dueSummaryDates(at, settings.copy(enabledSinceEpochMillis = at.minusDays(50).toInstant().toEpochMilli())).size)
    }
}
