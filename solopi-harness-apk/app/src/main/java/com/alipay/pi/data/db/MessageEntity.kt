package com.alipay.pi.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room Entity representing a single chat message within a conversation.
 * Foreign key to [ConversationEntity] with CASCADE delete.
 */
@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("conversationId")]
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val conversationId: String,
    val role: String,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    /** Serialized JSON of tool_calls list for assistant messages. Null for other roles. */
    val toolCallsJson: String? = null,
    /** tool_call_id for tool role messages. Null for other roles. */
    val toolCallId: String? = null,
    /** Serialized JSON of attachments list (images/documents). Null if no attachments. */
    val attachmentsJson: String? = null,
    /** Tool name for tool-role messages, used to identify which tool produced screenshots. */
    val toolName: String? = null
)