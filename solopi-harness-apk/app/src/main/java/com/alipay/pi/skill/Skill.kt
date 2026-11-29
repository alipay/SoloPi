package com.alipay.pi.skill

/**
 * Base interface for all skills (tools).
 * Mirrors QwenPaw's plugin register_tool() pattern.
 */
interface Skill {
    /** Unique skill identifier */
    val id: String

    /** Human-readable display name (defaults to id) */
    val displayName: String get() = id

    /** Skill description for UI display */
    val description: String get() = ""

    /** Skill category for grouping: "builtin", "mcp", "custom" */
    val category: String get() = "builtin"

    /** Whether this skill's content can be edited by the user */
    val isEditable: Boolean get() = true

    /** Whether this skill can be deleted by the user */
    val isDeletable: Boolean get() = true

    /** Tool definitions this skill exposes to the LLM */
    fun getToolDefinitions(): List<ToolDefinition>

    /** Execute a tool call and return the result */
    suspend fun execute(toolCall: ToolCall): ToolResult
}
