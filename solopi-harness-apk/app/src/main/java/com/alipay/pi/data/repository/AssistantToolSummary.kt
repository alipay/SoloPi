package com.alipay.pi.data.repository

import com.alipay.pi.data.model.ChatMessage

/** The tool summary belongs to the chat display, not the model's previous response. */
internal fun assistantContentForApi(message: ChatMessage): String {
    if (message.role != "assistant") return message.content
    val calls = message.toolCalls?.takeIf { it.isNotEmpty() } ?: return message.content
    val summary = calls.joinToString("\n") { "🔧 调用工具: ${it.function.name}" }
    if (message.content == summary) return ""
    val suffix = "\n$summary"
    return if (message.content.endsWith(suffix)) message.content.dropLast(suffix.length) else message.content
}
