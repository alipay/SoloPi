package com.alipay.pi.ui.chat

import android.graphics.Bitmap
import com.alipay.pi.R
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.repository.assistantContentForApi
import com.google.gson.JsonParser

internal data class ChatTimeline(
    val messages: List<ChatMessage> = emptyList(),
    val replyDraft: ChatMessage? = null,
    val conversationId: String? = null,
    val historyLoadFailed: Boolean = false,
) {
    fun forConversation(id: String?): ChatTimeline? = takeIf { id != null && conversationId == id }

    fun commitReply(index: Int, reply: ChatMessage): ChatTimeline =
        copy(messages = messages.toMutableList().apply { this[index] = reply }, replyDraft = null)
}

internal data class ChatPreviewFrame(val open: Boolean, val bitmap: Bitmap? = null)

internal data class ChatTurnPresentation(
    val key: Long,
    val user: ChatMessage?,
    val replies: List<ChatMessage>,
    val progress: List<ChatProgressStage>,
)

internal data class ChatExecutionStep(
    val id: String,
    val name: String,
    val receipt: ChatMessage?,
    val narration: String? = null,
)

internal data class ChatProgressStage(val actions: List<ChatExecutionStep>, val narration: String?) {
    val key get() = actions.first().id
    val label get() = chatToolLabel(actions.first().name)
    val lastAction get() = actions.last()
}

internal enum class ChatProgressOutcome { PENDING, RETURNED, BLOCKED, UNCONFIRMED }

internal fun draftReply(content: String, toolNames: Set<String>): String? {
    val text = assistantReply(content)
    return text.takeIf {
        it.isNotBlank() && !containsLeakedModelToolCall(it, toolNames) && !it.contains("<|tool_call")
    }
}

internal fun canStreamReplyDraft(
    toolsOffered: Boolean,
    startWithTakeover: Boolean,
    userRequestsTakeover: Boolean,
    directWechatSend: Boolean,
): Boolean = !toolsOffered && !startWithTakeover && !userRequestsTakeover && !directWechatSend

internal fun chatTurns(messages: List<ChatMessage>): List<ChatTurnPresentation> {
    val turns = mutableListOf<ChatTurnPresentation>()
    var user: ChatMessage? = null
    val turnMessages = mutableListOf<ChatMessage>()

    fun appendTurn() {
        val replies = mutableListOf<ChatMessage>()
        for (message in turnMessages) {
            if (message.role != "assistant" || !message.toolCalls.isNullOrEmpty()) continue
            val text = assistantReply(assistantContentForApi(message))
            if (text.isNotBlank() || !message.attachments.isNullOrEmpty()) {
                replies += if (text == message.content) message else message.copy(content = text)
            }
        }
        val receipts = turnMessages.filter { it.role == "tool" }
        val byId = receipts.associateBy { it.toolCallId }
        val steps = turnMessages.flatMap { message ->
            val calls = message.toolCalls.orEmpty()
            val narration = calls.takeIf { it.isNotEmpty() }?.let { progressNarration(message) }
            calls.mapIndexed { index, call ->
                ChatExecutionStep(call.id, call.function.name, byId[call.id],
                    narration.takeIf { index == 0 })
            }
        }
        val knownIds = steps.mapTo(mutableSetOf()) { it.id }
        val allSteps = steps +
            receipts.filter { it.toolCallId !in knownIds }.map {
                ChatExecutionStep(it.timestamp.toString(), it.toolName.orEmpty(), it)
            }
        if (user != null || replies.isNotEmpty() || allSteps.isNotEmpty()) {
            turns += ChatTurnPresentation(
                key = user?.timestamp ?: turnMessages.first().timestamp,
                user = user,
                replies = if (allSteps.isEmpty()) replies else replies.takeLast(1),
                progress = chatProgressStages(allSteps),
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
    appendTurn()
    return turns
}

private const val THINK_OPEN = "<think>"
private const val THINK_CLOSE = "</think>"

internal fun assistantReply(content: String): String {
    var remaining = content.trimStart()
    if (!remaining.startsWith(THINK_OPEN, ignoreCase = true)) {
        return if (THINK_OPEN.startsWith(remaining, ignoreCase = true)) "" else content
    }
    while (remaining.startsWith(THINK_OPEN, ignoreCase = true)) {
        val end = remaining.indexOf(THINK_CLOSE, startIndex = THINK_OPEN.length, ignoreCase = true)
        if (end < 0) return ""
        remaining = remaining.substring(end + THINK_CLOSE.length).trimStart()
    }
    return if (THINK_OPEN.startsWith(remaining, ignoreCase = true)) "" else remaining
}

private fun progressNarration(message: ChatMessage): String? {
    val toolNames = message.toolCalls.orEmpty().mapTo(mutableSetOf()) { it.function.name }
    return draftReply(assistantContentForApi(message), toolNames)?.lineSequence()?.map(String::trim)
        ?.firstOrNull { it.isNotEmpty() }?.takeIf { text ->
            text.length <= 100 && text.any(Char::isLetter) &&
                text.none { it in "<>{}`" } && toolNames.none { text.contains(it, ignoreCase = true) }
        }
}

internal fun chatProgressStages(steps: List<ChatExecutionStep>): List<ChatProgressStage> = buildList {
    var observations = mutableListOf<ChatExecutionStep>()
    fun appendObservations() {
        if (observations.isEmpty()) return
        add(ChatProgressStage(observations, observations.lastOrNull { it.narration != null }?.narration))
        observations = mutableListOf()
    }
    for (step in steps) {
        if (chatToolLabel(step.name) == R.string.chat_action_observe) {
            observations += step
        } else {
            appendObservations()
            add(ChatProgressStage(listOf(step), step.narration))
        }
    }
    appendObservations()
}

internal fun visibleChatProgress(stages: List<ChatProgressStage>) = stages.takeLast(3)

internal fun chatPreviewExpandedWidth(availableWidth: Float, availableHeight: Float): Float =
    minOf(availableWidth * 0.55f, (availableHeight - 64f).coerceAtLeast(0f) * 9f / 16f, 216f)

internal fun chatProgressOutcome(step: ChatExecutionStep): ChatProgressOutcome {
    val result = step.receipt?.content?.removePrefix("[${step.name}] ")?.trim()
        ?: return ChatProgressOutcome.PENDING
    if (result.isBlank() || result.startsWith(INTERRUPTED_ACTION_RECEIPT) ||
        result.startsWith(PERMISSION_SKIPPED_RECEIPT)) return ChatProgressOutcome.UNCONFIRMED
    if (result.startsWith('{') && result.length <= 16_384) {
        val blocked = runCatching {
            val success = JsonParser.parseString(result).asJsonObject.getAsJsonPrimitive("success")
            success?.isBoolean == true && !success.asBoolean
        }.getOrDefault(false)
        if (blocked) return ChatProgressOutcome.BLOCKED
    }
    return ChatProgressOutcome.RETURNED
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
