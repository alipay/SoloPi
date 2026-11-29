package com.alipay.pi.data.repository

import android.util.Log
import com.alipay.pi.data.db.ConversationDao
import com.alipay.pi.data.db.ConversationEntity
import com.alipay.pi.data.db.ConversationWithLastMessage
import com.alipay.pi.data.db.MessageDao
import com.alipay.pi.data.db.MessageEntity
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.MessageAttachment
import com.alipay.pi.data.model.OpenAIToolCallMsg
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repository for managing conversation persistence.
 * Conversations are stored in Room DB; messages are serialized/deserialized via Gson.
 */
@Singleton
class ConversationRepository @Inject constructor(
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val gson: Gson,
    private val attachmentStorage: AttachmentStorage
) {
    companion object {
        private const val TAG = "ConversationRepository"
    }

    /** Observe all conversations, sorted by updatedAt DESC (newest first). */
    fun observeAllConversations(): Flow<List<ConversationEntity>> =
        conversationDao.observeAll()

    /** Observe all conversations that have at least one message, with last message preview. */
    fun observeAllWithLastMessage(): Flow<List<ConversationWithLastMessage>> =
        conversationDao.observeAllWithLastMessage()

    /** Get all conversations once. */
    suspend fun getAllConversations(): List<ConversationEntity> =
        conversationDao.getAll()

    /** Create a new conversation and return its ID. */
    suspend fun createConversation(title: String, modelId: String? = null, modelName: String? = null): String {
        val id = java.util.UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        conversationDao.insert(
            ConversationEntity(
                id = id,
                title = title,
                modelId = modelId,
                modelName = modelName,
                createdAt = now,
                updatedAt = now
            )
        )
        return id
    }

    /** Create a new conversation with a pre-defined ID. */
    suspend fun createConversationWithTitle(id: String, title: String, modelId: String? = null, modelName: String? = null) {
        val now = System.currentTimeMillis()
        conversationDao.insert(
            ConversationEntity(
                id = id,
                title = title,
                modelId = modelId,
                modelName = modelName,
                createdAt = now,
                updatedAt = now
            )
        )
    }

    /** Update conversation title and timestamp. */
    suspend fun updateConversationTitle(id: String, title: String) {
        conversationDao.updateTitle(id, title)
    }

    /** Update conversation's updatedAt timestamp. */
    suspend fun touchConversation(id: String) {
        val entity = conversationDao.getById(id) ?: return
        conversationDao.update(entity.copy(updatedAt = System.currentTimeMillis()))
    }

    /** Delete a conversation and all its messages (CASCADE).
     * Also cleans up attachment files on disk. */
    suspend fun deleteConversation(id: String) {
        // Delete message attachment files first
        val messages = getMessages(id)
        messages.forEach { message ->
            message.attachments?.forEach { attachment ->
                attachmentStorage.deleteAttachment(attachment)
            }
        }
        // Delete conversation (messages cascade)
        conversationDao.delete(id)
        // Clean up conversation attachment folder
        attachmentStorage.cleanupConversationAttachments(id)
    }

    /** Load all messages for a conversation as ChatMessage domain models. */
    suspend fun getMessages(conversationId: String): List<ChatMessage> {
        return messageDao.getByConversation(conversationId).map { it.toChatMessage(gson) }
    }

    /** Observe messages for a conversation as ChatMessage domain models. */
    fun observeMessages(conversationId: String): Flow<List<ChatMessage>> {
        return messageDao.observeByConversation(conversationId).map { entities ->
            entities.map { it.toChatMessage(gson) }
        }
    }

    /** Save a single message to a conversation. */
    suspend fun saveMessage(conversationId: String, message: ChatMessage): Long {
        return messageDao.insert(message.toMessageEntity(conversationId, gson))
    }

    /** Save all messages for a conversation (replaces existing). */
    suspend fun saveAllMessages(conversationId: String, messages: List<ChatMessage>) {
        messageDao.deleteByConversation(conversationId)
        val entities = messages.map { it.toMessageEntity(conversationId, gson) }
        messageDao.insertAll(entities)
    }

    /** Delete all messages in a conversation. */
    suspend fun deleteMessages(conversationId: String) {
        messageDao.deleteByConversation(conversationId)
    }

    // --- Mapping helpers ---

    private fun MessageEntity.toChatMessage(gson: Gson): ChatMessage {
        val toolCalls: List<OpenAIToolCallMsg>? = toolCallsJson?.let { json ->
            try {
                val type = object : TypeToken<List<OpenAIToolCallMsg>>() {}.type
                gson.fromJson<List<OpenAIToolMsg>>(json, type) as? List<OpenAIToolCallMsg>
            } catch (e: Exception) {
                Log.w(TAG, "Failed to deserialize toolCallsJson", e)
                null
            }
        }
        val attachments: List<MessageAttachment>? = attachmentsJson?.let { json ->
            try {
                val type = object : TypeToken<List<MessageAttachment>>() {}.type
                gson.fromJson<List<MessageAttachment>>(json, type)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to deserialize attachmentsJson", e)
                null
            }
        }
        return ChatMessage(
            role = role,
            content = content,
            timestamp = timestamp,
            toolCalls = toolCalls,
            toolCallId = toolCallId,
            attachments = attachments,
            toolName = toolName
        )
    }

    private fun ChatMessage.toMessageEntity(conversationId: String, gson: Gson): MessageEntity {
        val tcJson = toolCalls?.let {
            try { gson.toJson(it) } catch (e: Exception) { null }
        }
        val attJson = attachments?.let {
            try { gson.toJson(it) } catch (e: Exception) { null }
        }
        return MessageEntity(
            conversationId = conversationId,
            role = role,
            content = content,
            timestamp = timestamp,
            toolCallsJson = tcJson,
            toolCallId = toolCallId,
            attachmentsJson = attJson,
            toolName = toolName
        )
    }

    /** Placeholder type for Gson deserialization - it's actually OpenAIToolCallMsg */
    private class OpenAIToolMsg
}