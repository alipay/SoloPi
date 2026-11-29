package com.alipay.pi.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Room Entity representing a chat conversation/session.
 * Sorted by [updatedAt] DESC so that the most recent conversation appears first.
 */
@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    val title: String,
    val modelId: String?,
    val modelName: String?,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)