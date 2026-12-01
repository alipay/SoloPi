package com.alipay.pi.ui.chat

import com.alipay.pi.R
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.repository.assistantContentForApi

internal data class ChatTurnPresentation(
    val key: Long,
    val user: ChatMessage?,
    val replies: List<ChatMessage>,
    val steps: List<ChatExecutionStep>,
    val reasoning: List<String>,
)

internal data class ChatExecutionStep(val id: String, val name: String, val receipt: ChatMessage?)

internal fun currentToolNarration(message: ChatMessage?): String? {
    if (message?.role != "assistant" || message.toolCalls.isNullOrEmpty()) return null
    val text = splitAssistantText(assistantContentForApi(message)).reply.trim()
    val toolNames = message.toolCalls.mapTo(mutableSetOf()) { it.function.name }
    return text.takeIf { it.isNotBlank() && !containsLeakedModelToolCall(it, toolNames) }
}

internal fun chatTurns(messages: List<ChatMessage>, running: Boolean): List<ChatTurnPresentation> {
    val turns = mutableListOf<ChatTurnPresentation>()
    var user: ChatMessage? = null
    val turnMessages = mutableListOf<ChatMessage>()

    fun appendTurn(hideDraft: Boolean = false) {
        val replies = mutableListOf<ChatMessage>()
        val reasoning = mutableListOf<String>()
        for (message in turnMessages) {
            if (message.role != "assistant") continue
            val text = splitAssistantText(assistantContentForApi(message))
            text.reasoning?.let { reasoning += it }
            if (!hideDraft && message.toolCalls.isNullOrEmpty() &&
                (text.reply.isNotBlank() || !message.attachments.isNullOrEmpty())
            ) {
                replies += if (text.reply == message.content) message else message.copy(content = text.reply)
            }
        }
        val receipts = turnMessages.filter { it.role == "tool" }
        val byId = receipts.associateBy { it.toolCallId }
        val calls = turnMessages.flatMap { it.toolCalls.orEmpty() }
        val knownIds = calls.mapTo(mutableSetOf()) { it.id }
        val steps = calls.map { ChatExecutionStep(it.id, it.function.name, byId[it.id]) } +
            receipts.filter { it.toolCallId !in knownIds }.map {
                ChatExecutionStep(it.timestamp.toString(), it.toolName.orEmpty(), it)
            }
        if (user != null || replies.isNotEmpty() || steps.isNotEmpty() || reasoning.isNotEmpty()) {
            turns += ChatTurnPresentation(
                key = user?.timestamp ?: turnMessages.first().timestamp,
                user = user,
                replies = if (steps.isEmpty()) replies else replies.takeLast(1),
                steps = steps,
                reasoning = reasoning,
            )
        }
    }

    for (message in messages) {
        if (message.role == "user") {
            appendTurn()
            user = message
            turnMessages.clear()
        } else {
            turnMessages += message
        }
    }
    appendTurn(hideDraft = running)
    return turns
}

private const val THINK_OPEN = "<think>"
private const val THINK_CLOSE = "</think>"

private data class AssistantText(val reply: String, val reasoning: String? = null)

private fun splitAssistantText(content: String): AssistantText {
    var remaining = content.trimStart()
    if (!remaining.startsWith(THINK_OPEN, ignoreCase = true)) return AssistantText(content)

    val reasoning = buildString {
        while (remaining.startsWith(THINK_OPEN, ignoreCase = true)) {
            remaining = remaining.drop(THINK_OPEN.length)
            val end = remaining.indexOf(THINK_CLOSE, ignoreCase = true)
            val thought = if (end >= 0) remaining.substring(0, end) else remaining
            if (thought.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(thought.trim())
            }
            remaining = if (end >= 0) remaining.substring(end + THINK_CLOSE.length).trimStart() else ""
        }
    }
    return AssistantText(reply = remaining, reasoning = reasoning.takeIf { it.isNotEmpty() })
}

internal fun chatToolLabel(name: String): Int = when (name.removePrefix("secondary_").removePrefix("phone_")) {
    "open_app", "open_scheme" -> R.string.chat_action_open
    "screenshot", "read_screen_text", "read_screen", "get_ui_tree", "get_current_app" -> R.string.chat_action_observe
    "click", "click_element", "click_element_at", "click_image", "click_if_exists", "click_element_if_exists_at" -> R.string.chat_action_click
    "swipe", "scroll", "swipe_element" -> R.string.chat_action_scroll
    "input_text", "type_text", "paste_text" -> R.string.chat_action_input
    "request_takeover" -> R.string.chat_action_takeover
    else -> R.string.chat_action_other
}
