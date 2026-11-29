package com.alipay.pi.data.model

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName

/** OpenAI function calling request with tools */
data class OpenAIToolRequest(
    val model: String,
    val messages: List<OpenAIToolMessage>,
    val tools: List<OpenAIToolDef>? = null,
    val stream: Boolean = true,
    @SerializedName("max_tokens") val maxTokens: Int = 8192,
    val temperature: Float = 0.7f
)

/**
 * OpenAI message supporting both plain text content and multimodal content array.
 * - Text-only: content = "hello", contentParts = null → serialized as content: "hello"
 * - Multimodal: content = null, contentParts = [...] → serialized as content: [...]
 * - Tool/assistant: content, tool_calls, tool_call_id as before
 */
data class OpenAIToolMessage(
    val role: String,
    val content: String? = null,
    @SerializedName("tool_calls") val toolCalls: List<OpenAIToolCallMsg>? = null,
    @SerializedName("tool_call_id") val toolCallId: String? = null,
    /** Multimodal content parts (image + text). When non-null, takes precedence over content. */
    @Transient val contentParts: List<ContentPart>? = null
) {
    /**
     * Custom serialization: if contentParts is non-empty, content field should be the array.
     * Gson won't handle this automatically, so we use a TypeAdapter or workaround.
     * Instead, ChatRepository will handle the serialization by checking contentParts.
     */
}

/** A single part in a multimodal content array */
sealed class ContentPart {
    data class TextPart(
        val type: String = "text",
        val text: String
    ) : ContentPart()

    data class ImageUrlPart(
        val type: String = "image_url",
        @SerializedName("image_url") val imageUrl: ImageUrl
    ) : ContentPart()

    /**
     * Document part for file attachments (PDF, TXT, Word, etc.).
     * Uses the same base64 data URI format as image_url for compatibility
     * with models that support document inputs (e.g. GPT-4o, Claude, Qwen-VL).
     */
    data class DocumentPart(
        val type: String = "image_url",
        @SerializedName("image_url") val imageUrl: ImageUrl
    ) : ContentPart()
}

data class ImageUrl(
    val url: String  // "data:image/jpeg;base64,..." or https URL
)

data class OpenAIToolDef(
    val type: String = "function",
    val function: OpenAIFunctionDef
)

data class OpenAIFunctionDef(
    val name: String,
    val description: String,
    val parameters: JsonObject
)

data class OpenAIToolCallMsg(
    val id: String,
    val type: String = "function",
    val function: OpenAIFunctionCall
)

data class OpenAIFunctionCall(
    val name: String,
    val arguments: String // JSON string
)

/** Stream chunk with tool_calls support */
data class OpenAIStreamChunkWithTools(
    val id: String?,
    val choices: List<StreamChoiceWithTools>?,
    val model: String?
)

data class StreamChoiceWithTools(
    val index: Int,
    val delta: DeltaWithTools?,
    @SerializedName("finish_reason") val finishReason: String?
)

data class DeltaWithTools(
    val role: String?,
    val content: String?,
    @SerializedName("tool_calls") val toolCalls: List<DeltaToolCall>?
)

data class DeltaToolCall(
    val index: Int? = 0,
    val id: String? = null,
    val type: String? = null,
    val function: DeltaFunction? = null
)

data class DeltaFunction(
    val name: String? = null,
    val arguments: String? = null
)