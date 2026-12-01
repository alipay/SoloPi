package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.ChatMessage

internal fun nextMessageTimestamp(messages: List<ChatMessage>): Long =
    maxOf(System.currentTimeMillis(), (messages.maxOfOrNull { it.timestamp } ?: 0L) + 1)

internal fun interruptedToolMessages(
    calls: List<ValidatedModelToolCall>,
    completedIds: Set<String>,
    firstTimestamp: Long,
    pausedForPermission: Boolean = false,
): List<ChatMessage> = calls.filter { it.call.id !in completedIds }.mapIndexed { index, validated ->
    val status = if (pausedForPermission) "Skipped while waiting for a device permission."
        else "Interrupted. The action may have already started; check its actual result before retrying."
    ChatMessage(
        role = "tool",
        content = "[${validated.call.name}] $status",
        timestamp = firstTimestamp + index,
        toolCallId = validated.call.id,
        toolName = validated.call.name
    )
}
