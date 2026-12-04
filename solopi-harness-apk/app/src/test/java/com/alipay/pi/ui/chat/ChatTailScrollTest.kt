package com.alipay.pi.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTailScrollTest {
    @Test fun scrollingIntoHistoryStopsFollowingAcrossStreamUpdates() {
        val following = followLatestAfterScroll(true, 12f, true, true, true)
        assertFalse(following)
        assertNull(chatTailScrollTarget(following, false, true, itemCount = 4))
        assertNull(chatTailScrollTarget(following, false, true, itemCount = 5))
        assertFalse(followLatestAfterScroll(following, 0f, false, false, false))
    }

    @Test fun onlyReachingTheTailResumesFollowingDuringADragOrFling() {
        for (fromUserInput in listOf(true, false)) {
            assertFalse(followLatestAfterScroll(false, -12f, fromUserInput, true, true))
            assertTrue(followLatestAfterScroll(false, -12f, fromUserInput, true, false))
        }
        assertTrue(followLatestAfterScroll(true, 0f, true, true, true))
    }

    @Test fun followingMovesToTailOnlyAfterScrollSettlesAndLayoutHasContent() {
        assertNull(chatTailScrollTarget(true, true, true, itemCount = 4))
        assertNull(chatTailScrollTarget(true, false, true, itemCount = 0))
        assertNull(chatTailScrollTarget(true, false, true, itemCount = 1))
        assertEquals(3, chatTailScrollTarget(true, false, true, itemCount = 4))
        assertNull(chatTailScrollTarget(true, false, false, itemCount = 4))
    }
}
