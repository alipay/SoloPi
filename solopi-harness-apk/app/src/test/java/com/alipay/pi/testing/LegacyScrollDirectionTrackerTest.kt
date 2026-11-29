package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyScrollDirectionTrackerTest {
    private val node = LegacyScrollDirectionTracker.Identity("fixture", 1, "fixture:id/list", "List", 0, 0, 100, 200)

    @Test fun comparesOnlyMatchingRecentValidPositions() {
        val tracker = LegacyScrollDirectionTracker()
        assertNull(tracker.observe(node, 100, 0, 20, 0, 100))
        assertEquals("up", tracker.observe(node, 200, 0, 40, 0, 100))
        assertEquals("down", tracker.observe(node, 300, 0, 10, 0, 100))
        assertNull(tracker.observe(node.copy(windowId = 2), 400, 0, 30, 0, 100))
        assertNull(tracker.observe(node, 2_000, 0, 40, 0, 100))
        assertNull(tracker.observe(node, 2_100, -1, 40, 0, 100))
        assertNull(tracker.observe(node, 2_200, 0, 60, 0, 100))
        assertNull(tracker.observe(node, 2_300, 0, 60, 0, 100))
        tracker.reset()
        assertNull(tracker.observe(node, 2_400, 0, 80, 0, 100))
    }

    @Test fun listIndicesRequireConsistentMovementAndStableItemCount() {
        val tracker = LegacyScrollDirectionTracker()
        val list = node.copy(className = "android.widget.ListView")
        fun sample(time: Long, first: Int, last: Int, count: Int = 100) =
            tracker.observe(list, time, -1, -1, -1, -1, first, last, count)
        assertNull(sample(100, 0, 9))
        assertEquals("up", sample(200, 3, 12))
        assertEquals("down", sample(300, 1, 10))
        assertNull(sample(400, 2, 9))
        assertNull(sample(500, 4, 13, 101))
        assertNull(sample(600, -1, 9))
        assertNull(sample(700, 5, 14))
        assertNull(tracker.observe(node, 800, -1, -1, -1, -1, 5, 14, 100))
    }
}
