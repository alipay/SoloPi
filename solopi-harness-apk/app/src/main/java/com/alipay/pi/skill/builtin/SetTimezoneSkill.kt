package com.alipay.pi.skill.builtin

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.data.db.MemorySource
import com.alipay.pi.memory.MemoryWriteRules
import com.alipay.pi.memory.currentChatMemoryTurn
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import java.util.TimeZone

/**
 * Built-in skill: Set user timezone preference.
 * Stores the user's preferred timezone in memory for use by other tools.
 */
class SetTimezoneSkill(private val memoryManager: MemoryManager) : Skill {
    override val id = "builtin_set_timezone"
    override val displayName = "时区设置"
    override val description = "设置用户首选时区（IANA 格式，如 Asia/Shanghai）。设置后会被长期记忆，所有时间相关操作将使用此时区。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("timezone", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "IANA 时区标识符（如 Asia/Shanghai、America/New_York、Europe/London）")
                })
                add("quote", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "用户要求设置时区的完整原话")
                })
            })
            add("required", JsonArray().apply { add("timezone") })
        }

        return listOf(
            ToolDefinition(
                name = "set_user_timezone",
                description = "设置用户首选时区。设置后会被记忆，用于所有时间相关操作。",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return when (toolCall.name) {
            "set_user_timezone" -> setTimezone(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
    }

    private suspend fun setTimezone(toolCall: ToolCall): ToolResult {
        val timezone = toolCall.arguments.get("timezone")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: timezone", isError = true)

        // Validate timezone
        val availableIds = TimeZone.getAvailableIDs()
        if (timezone !in availableIds) {
            return ToolResult(
                toolCallId = toolCall.id,
                content = "Invalid timezone: '$timezone'. Please use a valid IANA timezone identifier (e.g. Asia/Shanghai, America/New_York).",
                isError = true
            )
        }

        val turn = currentChatMemoryTurn()?.takeIf { it.useMemory && it.conversationId != null }
            ?: return toolCall.memoryError("Setting a timezone requires an active chat turn")
        val quote = MemoryWriteRules.providedQuote(turn.userText, toolCall.memoryArg("quote").orEmpty())
            ?: return toolCall.memoryError("Quote the user's timezone preference")
        val city = timezone.substringAfterLast('/').replace('_', ' ')
        val named = quote.contains(timezone, ignoreCase = true) || quote.contains(city, ignoreCase = true) ||
            (timezone == "Asia/Shanghai" && listOf("中国标准时间", "北京时间", "上海时间").any(quote::contains))
        if (!named || MemoryWriteRules.blocksSave(turn.userText) || MemoryWriteRules.sensitive(turn.userText) ||
            MemoryWriteRules.isTemporary(quote) || MemoryWriteRules.forgets(quote) ||
            (!MemoryWriteRules.allowsExplicitSave(quote) && !quote.contains("设置") && !quote.contains("set", true))) {
            return toolCall.memoryError("The user's quote does not request this timezone preference")
        }
        return try {
            val change = memoryManager.saveFromChat(turn.agentId, "user_timezone", timezone, "timezone,preference,time",
                "preference", "user", MemorySource(quote, requireNotNull(turn.conversationId)), replaceTopic = true,
                allowed = turn.allowWrites)
                ?: return toolCall.memoryError("No timezone preference changed")
            turn.record(change)
            val tz = TimeZone.getTimeZone(timezone)
            val displayName = tz.getDisplayName(false, TimeZone.LONG)
            ToolResult(
                toolCallId = toolCall.id,
                content = "User timezone set to: $timezone ($displayName). This preference has been saved to memory."
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            ToolResult(
                toolCallId = toolCall.id,
                content = "Failed to save timezone preference",
                isError = true
            )
        }
    }
}
