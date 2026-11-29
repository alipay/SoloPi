package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.repository.parseModelJsonObject
import com.alipay.pi.skill.ToolCall
import java.io.IOException

/** Holds streamed calls until the entire batch is complete and valid. */
internal class ModelToolCallBatch {
    private data class Pending(
        var id: String? = null,
        var name: String? = null,
        val arguments: StringBuilder = StringBuilder()
    )

    private val pending = sortedMapOf<Int, Pending>()
    val size: Int get() = pending.size

    fun append(delta: StreamEvent.ToolCallDelta) {
        if (delta.index < 0) throw IOException("Invalid model tool call index")
        val call = pending.getOrPut(delta.index) { Pending() }
        if (delta.id != null) {
            if (call.id != null && call.id != delta.id) throw IOException("Model tool call identity changed")
            call.id = delta.id
        }
        if (delta.name != null) {
            if (call.name != null && call.name != delta.name) throw IOException("Model tool call name changed")
            call.name = delta.name
        }
        delta.arguments?.let(call.arguments::append)
    }

    /** Code security: validate every call before the caller can dispatch any side effect. */
    fun validate(finishReason: String?): List<ValidatedModelToolCall> {
        if (pending.isEmpty()) return emptyList()
        if (finishReason != "tool_calls") throw IOException("Model tool calls did not complete")
        val seenIds = mutableSetOf<String>()
        return pending.values.map { call ->
            val id = call.id?.takeIf { it.isNotBlank() }
                ?: throw IOException("Model tool call is missing its identity")
            val name = call.name?.takeIf { it.isNotBlank() }
                ?: throw IOException("Model tool call is missing its name")
            if (!seenIds.add(id)) throw IOException("Model tool call identity is duplicated")
            val json = call.arguments.toString()
            val arguments = try {
                parseModelJsonObject(json)
            } catch (e: IOException) {
                throw IOException("Model tool call arguments are incomplete or invalid")
            }
            ValidatedModelToolCall(
                OpenAIToolCallMsg(id = id, function = OpenAIFunctionCall(name, json)),
                ToolCall(id = id, name = name, arguments = arguments)
            )
        }
    }
}

internal data class ValidatedModelToolCall(
    val message: OpenAIToolCallMsg,
    val call: ToolCall
)

/** Remove only the failed streamed slot, preserving earlier history and committed calls. */
internal fun discardModelPlaceholder(
    messages: List<ChatMessage>,
    index: Int,
    timestamp: Long
): List<ChatMessage> {
    val message = messages.getOrNull(index) ?: return messages
    if (message.role != "assistant" || message.timestamp != timestamp || !message.toolCalls.isNullOrEmpty()) {
        return messages
    }
    return messages.filterIndexed { position, _ -> position != index }
}
