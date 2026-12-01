package com.alipay.pi.skill

import com.alipay.pi.service.permission.CapabilityPermission
import com.google.gson.JsonObject

/**
 * Tool definition compatible with OpenAI function calling schema.
 * Maps to QwenPaw's plugin tool registration.
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject // JSON Schema for parameters
)

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JsonObject
)

data class ToolResult(
    val toolCallId: String,
    val content: String,
    val isError: Boolean = false,
    val requiredPermission: CapabilityPermission? = null
)
