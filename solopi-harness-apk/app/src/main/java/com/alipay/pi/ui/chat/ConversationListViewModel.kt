package com.alipay.pi.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.db.ConversationEntity
import com.alipay.pi.data.db.ConversationWithLastMessage
import com.alipay.pi.data.repository.ConfigRepository
import com.alipay.pi.data.repository.ConversationRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for the conversation list sidebar.
 * Manages listing, creating, deleting conversations.
 * Conversations are sorted by updatedAt DESC (newest first).
 * Only conversations with at least one message are shown.
 */
@HiltViewModel
class ConversationListViewModel @Inject constructor(
    private val conversationRepository: ConversationRepository,
    private val configRepository: ConfigRepository
) : ViewModel() {

    /** Conversations with last message preview, sorted newest first. Empty conversations are excluded. */
    val conversationsWithLastMessage: StateFlow<List<ConversationWithLastMessage>> =
        conversationRepository.observeAllWithLastMessage()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Create a new conversation, persist it to DB, and return its ID.
     * Suspends until the DB insert completes so callers can safely load the conversation.
     * Note: The conversation will not appear in the list until it has at least one message.
     */
    suspend fun createConversation(title: String = "新对话"): String {
        val tempId = java.util.UUID.randomUUID().toString()
        val activeProfile = configRepository.activeProfileFlow.first()
        conversationRepository.createConversationWithTitle(
            id = tempId,
            title = title,
            modelId = activeProfile?.id,
            modelName = activeProfile?.modelName
        )
        return tempId
    }

    /** Delete a conversation by ID. */
    fun deleteConversation(id: String) {
        viewModelScope.launch {
            conversationRepository.deleteConversation(id)
        }
    }

    /** Update conversation title. */
    fun renameConversation(id: String, title: String) {
        viewModelScope.launch {
            conversationRepository.updateConversationTitle(id, title)
        }
    }
}