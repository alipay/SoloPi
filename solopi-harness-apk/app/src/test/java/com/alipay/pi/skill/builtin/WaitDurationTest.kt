package com.alipay.pi.skill.builtin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WaitDurationTest {
    @Test fun preservesMillisecondsAndTruncatesFractionalMilliseconds() {
        assertEquals(1001L, waitSecondsToMillis((1001L / 1000.0).toString()))
        assertEquals(1500L, waitSecondsToMillis("1.5009"))
        assertEquals(0L, waitSecondsToMillis("0"))
        assertEquals(Long.MAX_VALUE, waitSecondsToMillis("9223372036854775.807"))
    }

    @Test fun rejectsInvalidOrOverflowingDurations() {
        for (value in listOf("-0.001", "NaN", "Infinity", "9223372036854775.808")) {
            assertThrows(RuntimeException::class.java) { waitSecondsToMillis(value) }
        }
    }
}
