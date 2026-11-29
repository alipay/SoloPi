package com.alipay.pi.data.repository

import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.RunningConfig
import com.alipay.pi.data.model.ToolResultPruningConfig
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Prunes the message list sent to the LLM API to prevent 422 RequestTooLarge errors.
 *
 * Three-phase progressive pruning:
 * 1. Tool result pruning — truncate old tool results, strip base64 from old ones
 * 2. Attachment stripping — remove image base64 from old user/tool messages
 * 3. Hard cap — drop oldest messages until under size limit
 *
 * The original message list is never modified; pruning produces a new list
 * used only for the API request.
 */
@Singleton
class ContextPruner @Inject constructor() {

    companion object {
        /** Regex for base64 data URIs (images), reused from ChatViewModel/ChatRepository. */
        private val BASE64_DATA_URI_REGEX =
            Regex("data:image/[^;]+;base64,[A-Za-z0-9+/=]+")
        /** Regex for any base64 content (document attachments). */
        private val BASE64_GENERIC_URI_REGEX =
            Regex("data:[^;]+;base64,[A-Za-z0-9+/=]+")
    }

    /**
     * Prune messages to fit within [RunningConfig.maxInputLength] bytes.
     * Returns a new list; the original list is never modified.
     */
    fun prune(
        messages: List<ChatMessage>,
        config: RunningConfig
    ): List<ChatMessage> {
        val pruningConfig = config.lightContextConfig.toolResultPruningConfig
        val maxInputLength = config.maxInputLength

        if (!pruningConfig.enabled) {
            return messages
        }
        require(maxInputLength > 0) { "上下文大小限制必须大于 0" }

        // Phase 1: Tool result pruning
        val phase1 = pruneToolResults(messages, pruningConfig)

        // Phase 2: Estimate total size and strip attachments if needed
        val sizeAfterPhase1 = phase1.sumOf { estimateMessageSizeBytes(it).toLong() }

        val phase2 = if (sizeAfterPhase1 > maxInputLength) {
            stripOldAttachments(phase1, pruningConfig)
        } else {
            phase1
        }

        // Phase 3: Hard cap — drop oldest messages until under limit
        val sizeAfterPhase2 = phase2.sumOf { estimateMessageSizeBytes(it).toLong() }

        val phase3 = if (sizeAfterPhase2 > maxInputLength) {
            dropOldestToFit(phase2, maxInputLength)
        } else {
            phase2
        }

        val result = if (phase3.sumOf { estimateMessageSizeBytes(it).toLong() } > maxInputLength) {
            compactCurrentToolHistory(phase3, maxInputLength, pruningConfig)
        } else phase3

        val resultSize = result.sumOf { estimateMessageSizeBytes(it).toLong() }
        check(resultSize <= maxInputLength) {
            "CONTEXT_BUDGET_EXCEEDED: 当前请求与系统提示超过上下文限制，请缩短消息、减少附件或提高输入上限。"
        }

        return result
    }

    /** Compact only API copies; keep the current observation and every tool call/result pair. */
    private fun compactCurrentToolHistory(
        messages: List<ChatMessage>,
        maxBytes: Int,
        config: ToolResultPruningConfig
    ): List<ChatMessage> {
        val result = messages.toMutableList()
        val latestUser = result.indexOfLast { it.role == "user" }
        if (latestUser < 0) return messages
        val toolIndices = (latestUser + 1 until result.size).filter { result[it].role == "tool" }
        val latestImageIndex = toolIndices.lastOrNull { index ->
            result[index].attachments.orEmpty().any { it.type == "image" }
        }
        fun size() = result.sumOf { estimateMessageSizeBytes(it).toLong() }
        for (index in toolIndices) {
            if (size() <= maxBytes) break
            val message = result[index]
            if (index == latestImageIndex || message.toolName in config.exemptToolNames) continue
            val attachments = message.attachments ?: continue
            if (attachments.none { it.type == "image" }) continue
            result[index] = message.copy(
                content = message.content + "\n[Earlier screenshot omitted from context]",
                attachments = attachments.filterNot { it.type == "image" }.ifEmpty { null }
            )
        }
        // Preserve useful observations when possible; visibly mark text that must be shortened.
        for (index in toolIndices.dropLast(1)) {
            val excess = size() - maxBytes
            if (excess <= 0) break
            val message = result[index]
            if (message.toolName in config.exemptToolNames) continue
            val originalBytes = message.content.toByteArray(Charsets.UTF_8).size
            val target = (originalBytes.toLong() - excess).coerceAtLeast(512L).coerceAtMost(originalBytes.toLong()).toInt()
            if (target < originalBytes) result[index] = message.copy(content = truncateContent(message.content, target))
        }
        return result
    }

    /**
     * Estimate the byte size of a single ChatMessage for API transmission.
     * Uses UTF-8 byte length for strings; no tokenizer available.
     */
    fun estimateMessageSizeBytes(message: ChatMessage): Int {
        var size = 0L

        // Content: UTF-8 byte length
        size += message.content.toByteArray(Charsets.UTF_8).size

        // Role + structural JSON overhead (~50 bytes per message for {"role":"...",...})
        size += 50

        // Tool calls: estimate JSON serialization
        message.toolCalls?.forEach { tc ->
            size += 30 // structural overhead per tool call
            size += tc.id.toByteArray(Charsets.UTF_8).size
            size += tc.function.name.toByteArray(Charsets.UTF_8).size
            size += tc.function.arguments.toByteArray(Charsets.UTF_8).size
        }

        // Tool call ID
        message.toolCallId?.let { size += it.toByteArray(Charsets.UTF_8).size + 20 }

        // Attachments: estimate base64 cost
        message.attachments?.forEach { att ->
            if (!att.base64.isNullOrBlank()) {
                size += att.base64.toByteArray(Charsets.UTF_8).size
            } else if (att.uri.startsWith("/") && att.fileSize > 0) {
                // Base64 encoding expands by ~33%, plus data URI prefix
                size += (att.fileSize * 1.37).toLong().coerceAtMost(Int.MAX_VALUE.toLong()) + 50
            }
        }

        return size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    // ========================================================================
    // Phase 1: Tool Result Pruning
    // ========================================================================

    private fun pruneToolResults(
        messages: List<ChatMessage>,
        config: ToolResultPruningConfig
    ): List<ChatMessage> {
        // Find indices of tool-role messages (these are candidates for pruning)
        val toolIndices = messages.mapIndexedNotNull { index, msg ->
            if (msg.role == "tool") index else null
        }
        // Last N tool messages stay intact (but still subject to recentMsgMaxBytes)
        val recentToolIndices = toolIndices.takeLast(config.pruningRecentN.coerceAtLeast(0)).toSet()
        val lastUserIndex = messages.indexOfLast { it.role == "user" }
        val latestImageIndex = toolIndices.lastOrNull { index ->
            index > lastUserIndex && messages[index].attachments.orEmpty().any { it.type == "image" }
        }

        return messages.mapIndexed { index, msg ->
            when {
                msg.role != "tool" -> msg // Not a tool message — keep as-is
                (index in recentToolIndices || index == latestImageIndex) && msg.toolName !in config.exemptToolNames -> {
                    // Recent tool message — keep full but enforce recentMsgMaxBytes
                    val estimatedBytes = msg.content.toByteArray(Charsets.UTF_8).size
                    if (estimatedBytes > config.pruningRecentMsgMaxBytes) {
                        // Strip base64 from text content (visual context goes through attachments)
                        val stripped = stripBase64FromContent(msg.content)
                        val truncated = truncateContent(stripped, config.pruningRecentMsgMaxBytes)
                        msg.copy(content = truncated)
                    } else {
                        msg
                    }
                }
                msg.toolName in config.exemptToolNames -> msg // Exempt tool — keep as-is
                else -> {
                    // Old tool message: strip base64 + truncate + remove attachments
                    var content = stripBase64FromContent(msg.content)
                    content = truncateContent(content, config.pruningOldMsgMaxBytes)
                    if (msg.attachments.orEmpty().any { it.type == "image" }) {
                        content += "\n[Earlier screenshot omitted from context]"
                    }
                    msg.copy(content = content, attachments = null)
                }
            }
        }
    }

    // ========================================================================
    // Phase 2: Attachment Stripping
    // ========================================================================

    private fun stripOldAttachments(
        messages: List<ChatMessage>,
        config: ToolResultPruningConfig
    ): List<ChatMessage> {
        // Find the most recent user message index — keep its attachments
        val lastUserIdx = messages.indexOfLast { it.role == "user" }

        // Recent tool message indices (same logic as Phase 1)
        val toolIndices = messages.mapIndexedNotNull { index, msg ->
            if (msg.role == "tool") index else null
        }
        val recentToolIndices = toolIndices.takeLast(config.pruningRecentN.coerceAtLeast(0)).toSet()
        val latestImageIndex = toolIndices.lastOrNull { index ->
            index > lastUserIdx && messages[index].attachments.orEmpty().any { it.type == "image" }
        }

        return messages.mapIndexed { index, msg ->
            when {
                msg.role == "user" && index != lastUserIdx -> {
                    // Old user message: strip image attachments and base64 URIs
                    val strippedContent = stripBase64FromContent(msg.content, "[image]")
                    // Removing only base64 would let ChatRepository reload it from uri.
                    msg.copy(content = strippedContent, attachments = null)
                }
                msg.role == "tool" && index !in recentToolIndices && index != latestImageIndex &&
                        msg.toolName !in config.exemptToolNames -> {
                    // Already handled in Phase 1, but double-check attachment stripping
                    if (msg.attachments != null) {
                        msg.copy(attachments = null)
                    } else msg
                }
                else -> msg
            }
        }
    }

    // ========================================================================
    // Phase 3: Drop Oldest Messages to Fit
    // ========================================================================

    private fun dropOldestToFit(
        messages: List<ChatMessage>,
        maxInputLength: Int
    ): List<ChatMessage> {
        if (messages.isEmpty()) return messages

        val latestUserIndex = messages.indexOfLast { it.role == "user" }
        if (latestUserIndex < 0) return messages

        // A past user turn includes every assistant call and all its tool results.
        // Removing a whole turn cannot leave a tool result without its call.
        val turns = mutableListOf<MutableList<Int>>()
        for (index in 0 until latestUserIndex) {
            val message = messages[index]
            if (message.role == "system") continue
            if (message.role == "user" || turns.isEmpty()) turns.add(mutableListOf())
            turns.last().add(index)
        }

        var remainingSize = messages.sumOf { estimateMessageSizeBytes(it).toLong() }
        val removed = mutableSetOf<Int>()
        for (turn in turns) {
            if (remainingSize <= maxInputLength) break
            for (index in turn) {
                removed.add(index)
                remainingSize -= estimateMessageSizeBytes(messages[index])
            }
        }
        return messages.filterIndexed { index, _ -> index !in removed }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /** Strip base64 data URIs from content, replacing with a placeholder. */
    private fun stripBase64FromContent(
        content: String,
        placeholder: String = "[screenshot]"
    ): String {
        // First try image data URIs, then generic (document) data URIs
        var result = BASE64_DATA_URI_REGEX.replace(content, placeholder)
        result = BASE64_GENERIC_URI_REGEX.replace(result, "[attachment]")
        return result
    }

    /** Truncate content to [maxBytes] (UTF-8), appending an ellipsis indicator. */
    private fun truncateContent(content: String, maxBytes: Int): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val budget = maxBytes.coerceAtLeast(0)
        if (bytes.size <= budget) return content

        val marker = "\n...[truncated, original ${bytes.size}B]...\n"
        val markerSize = marker.toByteArray(Charsets.UTF_8).size
        if (budget < markerSize) return "[...]".take(budget)
        val available = budget - markerSize
        var headEnd = available - available / 3
        while (headEnd > 0 && (bytes[headEnd].toInt() and 0xC0) == 0x80) headEnd--
        var tailStart = bytes.size - available / 3
        while (tailStart < bytes.size && (bytes[tailStart].toInt() and 0xC0) == 0x80) tailStart++
        return String(bytes, 0, headEnd, Charsets.UTF_8) + marker +
            String(bytes, tailStart, bytes.size - tailStart, Charsets.UTF_8)
    }
}
