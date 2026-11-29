package com.alipay.pi.data.model

/**
 * Represents a single attachment in a chat message.
 * Can be an image (local path or base64) or a document file.
 */
data class MessageAttachment(
    val type: String,          // "image" or "document"
    val uri: String,           // local file URI or content:// URI
    val mimeType: String? = null,  // e.g. "image/png", "application/pdf"
    val fileName: String? = null,  // original file name
    val fileSize: Long = 0,    // file size in bytes
    val base64: String? = null // base64-encoded content (for images sent to API)
)

data class ChatMessage(
    val role: String, // "user", "assistant", "system", "tool"
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    /** assistant 消息携带的 tool_calls，多轮 tool calling 时需回传给 API */
    val toolCalls: List<OpenAIToolCallMsg>? = null,
    /** tool 角色消息对应的 tool_call_id，API 要求此字段 */
    val toolCallId: String? = null,
    /** Attachments: images or documents associated with this message */
    val attachments: List<MessageAttachment>? = null,
    /** Tool name for tool-role messages, used to identify which tool produced screenshots */
    val toolName: String? = null
)