package com.alipay.pi.skill.builtin

import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import java.text.SimpleDateFormat
import java.util.*

/**
 * Built-in skill: Get current time.
 * Equivalent to QwenPaw's get_current_time tool.
 */
class GetCurrentTimeSkill : Skill {
    override val id = "builtin_get_current_time"
    override val displayName = "时间查询"
    override val description = "获取当前日期和时间，支持按指定时区查询。用于需要知道当前时间、日期或星期几的场景。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("timezone", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "时区标识（如 Asia/Shanghai），默认使用系统时区")
                })
            })
        }
        return listOf(
            ToolDefinition(
                name = "get_current_time",
                description = "获取当前日期和时间",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val tz = toolCall.arguments.get("timezone")?.asString
        val timeZone = if (tz != null) TimeZone.getTimeZone(tz) else TimeZone.getDefault()
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault())
        sdf.timeZone = timeZone
        val result = sdf.format(Date())
        return ToolResult(toolCallId = toolCall.id, content = result)
    }
}
