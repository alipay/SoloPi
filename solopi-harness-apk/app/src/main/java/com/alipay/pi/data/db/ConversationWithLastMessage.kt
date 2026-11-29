package com.alipay.pi.data.db

/**
 * POJO for the conversation list query that joins the last message info.
 * Used to display conversation preview in the sidebar without a separate query per conversation.
 */
data class ConversationWithLastMessage(
    val id: String,
    val title: String,
    val modelId: String?,
    val modelName: String?,
    val createdAt: Long,
    val updatedAt: Long,
    /** Content of the last message in this conversation. Null if no messages exist. */
    val lastMessageContent: String?,
    /** Role of the last message sender (e.g. "user", "assistant", "tool"). Null if no messages exist. */
    val lastMessageRole: String?,
    /** Timestamp of the last message. Null if no messages exist. */
    val lastMessageTimestamp: Long?
)