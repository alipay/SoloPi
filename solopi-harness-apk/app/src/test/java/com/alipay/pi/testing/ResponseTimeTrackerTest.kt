package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponseTimeTrackerTest {
    @Test fun simultaneousChangeRequiresMatchingTimeAndSource() {
        org.junit.Assert.assertTrue(sameInstantResponseSource(42, "window/node", 42, "window/node"))
        org.junit.Assert.assertFalse(sameInstantResponseSource(42, "window/node", 41, "window/node"))
        org.junit.Assert.assertFalse(sameInstantResponseSource(42, "window/node", 42, "other/node"))
        org.junit.Assert.assertFalse(sameInstantResponseSource(42, null, 42, null))
        org.junit.Assert.assertFalse(sameInstantResponseSource(0, "window/node", 0, "window/node"))
    }
    private val tracker = ResponseTimeTracker { 100_000L }

    @Test fun latePreviewEventsAndEventsAfterStopDoNotEnterRecording() {
        val pkg = "com.example.target"
        tracker.start("recording", pkg, minEventTimeMs = 2_000L)
        tracker.accept(ResponseAccessibilityEventType.CLICK, pkg, 1_900L, "preview")
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, pkg, 2_100L)
        tracker.accept(ResponseAccessibilityEventType.CLICK, pkg, 2_200L, "recorded")
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, pkg, 2_350L)
        tracker.closeToNewEvents("recording")
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, pkg, 2_500L)
        val event = tracker.stop("recording").single()
        assertEquals("recorded", event.sourceLabel)
        assertEquals(150L, event.refreshTimeMs)
    }

    @Test
    fun `records first response and final refresh for target package`() {
        tracker.start("session", "com.example.target")
        tracker.accept(ResponseAccessibilityEventType.CLICK, "com.example.target", 1_000L, "submit")
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.other", 1_050L)
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.example.target", 1_080L)
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.example.target", 1_200L)

        val result = tracker.stop("session")

        assertEquals(1, result.size)
        assertEquals("submit", result.single().sourceLabel)
        assertEquals(80L, result.single().responseTimeMs)
        assertEquals(200L, result.single().refreshTimeMs)
        assertEquals(2, result.single().changeEventCount)
    }

    @Test
    fun `new click finalizes previous interaction and ignores empty click`() {
        tracker.start("session", "com.example.target")
        tracker.accept(ResponseAccessibilityEventType.CLICK, "com.example.target", 1_000L)
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.example.target", 1_100L)
        tracker.accept(ResponseAccessibilityEventType.CLICK, "com.example.target", 1_600L)

        val result = tracker.stop("session")

        assertEquals(1, result.size)
        assertEquals(100L, result.single().responseTimeMs)
    }

    @Test
    fun `change after quiet period does not extend refresh time`() {
        tracker.start("session", "com.example.target", quietPeriodMs = 3_000L)
        tracker.accept(ResponseAccessibilityEventType.CLICK, "com.example.target", 1_000L)
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.example.target", 1_100L)
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.example.target", 4_200L)

        val result = tracker.stop("session")

        assertEquals(1, result.size)
        assertEquals(100L, result.single().refreshTimeMs)
    }

    @Test
    fun `click without visual change does not create zero duration sample`() {
        tracker.start("session", "com.example.target")
        tracker.accept(ResponseAccessibilityEventType.CLICK, "com.example.target", 1_000L)

        assertTrue(tracker.stop("session").isEmpty())
    }

    @Test
    fun `quiet response is available during collection and is not duplicated on stop`() {
        tracker.start("session", "com.example.target", quietPeriodMs = 3_000L)
        tracker.accept(ResponseAccessibilityEventType.CLICK, "com.example.target", 1_000L)
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.example.target", 1_100L)
        assertTrue(tracker.drainCompleted("session", 4_099L).isEmpty())
        assertEquals(100L, tracker.drainCompleted("session", 4_100L).single().responseTimeMs)
        assertTrue(tracker.drainCompleted("session", 5_000L).isEmpty())
        assertTrue(tracker.stop("session").isEmpty())
    }

    @Test
    fun `failed persistence can restore drained events for final stop`() {
        tracker.start("session", "com.example.target")
        tracker.accept(ResponseAccessibilityEventType.CLICK, "com.example.target", 1_000L)
        tracker.accept(ResponseAccessibilityEventType.CONTENT_CHANGE, "com.example.target", 1_100L)
        val drained = tracker.drainCompleted("session", 4_100L)
        tracker.restoreCompleted("session", drained)
        assertTrue(tracker.drainCompleted("other", 5_000L).isEmpty())
        assertEquals(drained, tracker.stop("session"))
    }
}
