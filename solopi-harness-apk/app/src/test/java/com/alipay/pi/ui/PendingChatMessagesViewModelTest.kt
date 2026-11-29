package com.alipay.pi.ui

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PendingChatMessagesViewModelTest {
    @Test fun waitsForCorrectLoadedConversationAndIdleState() {
        val queue = PendingChatMessagesViewModel(SavedStateHandle())
        queue.enqueue(" first ")
        queue.enqueue("second")
        queue.enqueue("  ")
        assertNull(queue.takeFirstIfReady(null, null, false))
        assertNull(queue.takeFirstIfReady("a", null, false))
        assertNull(queue.takeFirstIfReady("a", "b", false))
        assertNull(queue.takeFirstIfReady("a", "a", true))
        assertEquals("first", queue.takeFirstIfReady("a", "a", false))
        assertEquals("second", queue.takeFirstIfReady("a", "a", false))
        assertNull(queue.takeFirstIfReady("a", "a", false))
    }

    @Test fun restoredStateRetainsOnlyPendingMessages() {
        val state = SavedStateHandle()
        val queue = PendingChatMessagesViewModel(state)
        queue.enqueue("one")
        queue.enqueue("two")
        assertEquals("one", queue.takeFirstIfReady("a", "a", false))
        val recreated = PendingChatMessagesViewModel(state)
        assertEquals("two", recreated.takeFirstIfReady("a", "a", false))
        assertNull(recreated.takeFirstIfReady("a", "a", false))
    }
}
