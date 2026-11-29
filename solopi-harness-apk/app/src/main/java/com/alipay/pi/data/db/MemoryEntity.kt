package com.alipay.pi.data.db

import androidx.room.*
import java.util.UUID

@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val topic: String,
    val content: String,
    val keywords: String,
    val scope: String,
    val type: String,
    val agentId: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0") val pending: Boolean = false,
    @ColumnInfo(defaultValue = "0") val pinned: Boolean = false,
    val replacesId: String? = null,
    val replacesVersion: Long? = null,
    internal val protectedText: String? = null
) {
    @Ignore var source: MemorySource? = null
}

data class MemorySource(val quote: String?, val conversationId: String)

@Fts4(contentEntity = MemoryEntity::class)
@Entity(tableName = "memories_fts")
data class MemoryFts(
    val content: String,
    val keywords: String
)
