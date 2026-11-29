package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManualResponseMarkerTest {
    @Test fun convertsReleaseTimeAndAcceptsOnlyFirstVerifiedTouch() {
        val marker = ManualResponseMarker(10_000)
        assertNull(marker.accept(8_000, 100, 8_150, 10_150, false))
        assertEquals(10_100L, marker.accept(8_000, 100, 8_150, 10_150, true))
        assertNull(marker.accept(8_200, 100, 8_310, 10_310, true))
    }

    @Test fun rejectsUnreliableTimesAndClosedSession() {
        val marker = ManualResponseMarker(10_000)
        assertNull(marker.accept(8_000, 100, 9_101, 11_101, true))
        assertNull(marker.accept(8_000, 200, 8_100, 10_100, true))
        assertNull(marker.accept(7_000, 100, 7_150, 9_150, true))
        assertNull(marker.accept(Long.MAX_VALUE, 1, 8_100, 10_100, true))
        marker.close()
        assertNull(marker.accept(8_000, 100, 8_150, 10_150, true))
    }
}
