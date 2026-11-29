package com.alipay.pi.skill.builtin

import android.content.Context
import android.os.Build
import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult

/**
 * Built-in skill: Get device information.
 * Android-specific tool not in QwenPaw desktop.
 */
class DeviceInfoSkill(private val context: Context) : Skill {
    override val id = "builtin_device_info"
    override val displayName = "设备信息"
    override val description = "获取当前 Android 设备的硬件和系统信息，包括品牌、型号、系统版本、API 级别等。用于需要了解设备环境的场景。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject())
        }
        return listOf(
            ToolDefinition(
                name = "get_device_info",
                description = "获取当前 Android 设备信息（型号、系统版本等）",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val info = buildString {
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Brand: ${Build.BRAND}")
            appendLine("Product: ${Build.PRODUCT}")
        }
        return ToolResult(toolCallId = toolCall.id, content = info)
    }
}
