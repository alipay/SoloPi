package com.alipay.pi.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel

/** Activity-scoped queue preserved across configuration changes and process recreation. */
class PendingChatMessagesViewModel(private val state: SavedStateHandle) : ViewModel() {
    private val key = "pendingChatMessages"
    val pending = state.getStateFlow(key, emptyList<String>())

    fun enqueue(value: String?) {
        val message = value?.trim()?.takeIf { it.isNotEmpty() } ?: return
        state[key] = pending.value + message
    }

    fun takeFirstIfReady(currentId: String?, loadedId: String?, isLoading: Boolean): String? {
        if (currentId == null || currentId != loadedId || isLoading) return null
        val current = pending.value
        val first = current.firstOrNull() ?: return null
        state[key] = current.drop(1)
        return first
    }
}
