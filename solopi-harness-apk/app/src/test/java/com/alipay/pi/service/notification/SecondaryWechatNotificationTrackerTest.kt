package com.alipay.pi.service.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryWechatNotificationTrackerTest {
    private val hash = secondaryWechatTextHash("message")

    @Test fun duplicateCallbackInvalidatesOldSignalAndIsNotReissued() {
        val tracker = SecondaryWechatNotificationTracker()
        val connection = tracker.connect()
        val first = (tracker.observe(connection, "key", 10, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        assertTrue(tracker.isCurrent(first))
        assertEquals(SecondaryWechatNotificationTracker.Observation.Duplicate, tracker.observe(connection, "key", 10, hash))
        assertFalse(tracker.isCurrent(first))
        assertEquals(SecondaryWechatNotificationTracker.Observation.Duplicate, tracker.observe(connection, "key", 10, hash))
    }

    @Test fun updateAndInvalidUpdateInvalidateEarlierToken() {
        val tracker = SecondaryWechatNotificationTracker()
        val connection = tracker.connect()
        val first = (tracker.observe(connection, "key", 10, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        val second = (tracker.observe(connection, "key", 11, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        assertFalse(tracker.isCurrent(first))
        assertTrue(tracker.isCurrent(second))
        assertEquals(SecondaryWechatNotificationTracker.Observation.Rejected, tracker.observe(connection, "key", 12, "invalid"))
        assertFalse(tracker.isCurrent(second))
        assertEquals(SecondaryWechatNotificationTracker.Observation.Duplicate, tracker.observe(connection, "key", 11, hash))
    }

    @Test fun removalAndDisconnectInvalidateWithoutTrustingTheirCause() {
        val tracker = SecondaryWechatNotificationTracker()
        val connection = tracker.connect()
        val first = (tracker.observe(connection, "key", 10, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        tracker.invalidate(connection, "key")
        assertFalse(tracker.isCurrent(first))
        assertEquals(SecondaryWechatNotificationTracker.Observation.Duplicate, tracker.observe(connection, "key", 10, hash))
        val second = (tracker.observe(connection, "other", 11, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        tracker.disconnect(connection)
        assertFalse(tracker.isCurrent(second))
        assertEquals(SecondaryWechatNotificationTracker.Observation.Rejected, tracker.observe(connection, "other", 12, hash))
    }

    @Test fun staleCallbacksCannotInvalidateNewConnection() {
        val tracker = SecondaryWechatNotificationTracker()
        val old = tracker.connect()
        val next = tracker.connect()
        val signal = (tracker.observe(next, "key", 10, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        tracker.invalidate(old, "key")
        tracker.disconnect(old)
        assertEquals(SecondaryWechatNotificationTracker.Observation.Rejected, tracker.observe(old, "key", 11, hash))
        assertTrue(tracker.isCurrent(signal))
    }

    @Test fun boundedHistoryFailsClosedInsteadOfForgettingPreviouslySeenEvents() {
        val tracker = SecondaryWechatNotificationTracker(maxEvents = 1)
        val connection = tracker.connect()
        val first = (tracker.observe(connection, "key", 10, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        assertEquals(SecondaryWechatNotificationTracker.Observation.Rejected, tracker.observe(connection, "key", 11, hash))
        assertFalse(tracker.isCurrent(first))
        assertEquals(SecondaryWechatNotificationTracker.Observation.Duplicate, tracker.observe(connection, "key", 10, hash))
    }

    @Test fun appRemovalDuringOwnedReadNeedsSeparateVisualProof() {
        val tracker = SecondaryWechatNotificationTracker()
        val connection = tracker.connect()
        val signal = (tracker.observe(connection, "key", 10, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
        assertTrue(tracker.beginOwnedRead(signal, 100))
        tracker.removed(connection, "key", 10, canceledByApp = true, elapsedNow = 200)
        assertFalse(tracker.wasVerifiedAfterRemoval(signal))
        assertTrue(tracker.acceptVerifiedRead(signal, 300))
        assertTrue(tracker.wasVerifiedAfterRemoval(signal))
        tracker.endOwnedRead(signal)
        assertFalse(tracker.wasVerifiedAfterRemoval(signal))
    }

    @Test fun onlyAnExactAppRemovalWithinTheOwnedReadCanContinue() {
        data class Removal(val owned: Boolean, val postedAt: Long, val byApp: Boolean, val elapsed: Long)
        val invalidRemovals = listOf(
            Removal(false, 10, true, 200),
            Removal(true, 10, false, 200),
            Removal(true, 11, true, 200),
            Removal(true, 10, true, 60_101),
        )
        for (removal in invalidRemovals) {
            val tracker = SecondaryWechatNotificationTracker()
            val connection = tracker.connect()
            val signal = (tracker.observe(connection, "key", 10, hash) as SecondaryWechatNotificationTracker.Observation.New).signal
            if (removal.owned) assertTrue(tracker.beginOwnedRead(signal, 100))
            tracker.removed(connection, "key", removal.postedAt, removal.byApp, removal.elapsed)
            assertFalse(tracker.acceptVerifiedRead(signal, removal.elapsed))
            assertFalse(tracker.isCurrent(signal))
        }
    }

    @Test fun newMessageForTheSameTitleInvalidatesAnEarlierVerifiedRead() {
        val tracker = SecondaryWechatNotificationTracker()
        val connection = tracker.connect()
        val title = secondaryWechatTextHash("contact")
        val signal = (tracker.observe(connection, "key", 10, hash, title) as SecondaryWechatNotificationTracker.Observation.New).signal
        assertTrue(tracker.beginOwnedRead(signal, 100))
        tracker.removed(connection, "key", 10, canceledByApp = true, elapsedNow = 200)
        assertTrue(tracker.acceptVerifiedRead(signal, 300))
        val replacement = tracker.observe(connection, "new-key", 11, hash, title) as SecondaryWechatNotificationTracker.Observation.New
        assertFalse(tracker.wasVerifiedAfterRemoval(signal))
        assertTrue(tracker.isCurrent(replacement.signal))
    }
}
