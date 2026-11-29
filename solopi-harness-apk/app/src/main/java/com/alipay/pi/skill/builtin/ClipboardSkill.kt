package com.alipay.pi.skill.builtin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Built-in skill: Clipboard operations.
 * Provides read/write access to the Android system clipboard.
 */
class ClipboardSkill(private val context: Context) : Skill {
    override val id = "builtin_clipboard"
    override val displayName = "剪贴板"
    override val description = "读写 Android 系统剪贴板。可以读取当前剪贴板中的文本内容，或将文本写入剪贴板供其他应用粘贴使用。"

    override fun getToolDefinitions(): List<ToolDefinition> {
        val readParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject())
        }

        val writeParams = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("text", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "要写入剪贴板的文本内容")
                })
            })
            add("required", JsonArray().apply { add("text") })
        }

        return listOf(
            ToolDefinition(
                name = "read_clipboard",
                description = "读取系统剪贴板中的文本内容",
                parameters = readParams
            ),
            ToolDefinition(
                name = "write_clipboard",
                description = "将文本内容写入系统剪贴板",
                parameters = writeParams
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return when (toolCall.name) {
            "read_clipboard" -> readClipboard(toolCall)
            "write_clipboard" -> writeClipboard(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
    }

    private suspend fun readClipboard(toolCall: ToolCall): ToolResult {
        return withContext(Dispatchers.Main) {
            try {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = clipboard.primaryClip
                val text = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(context).toString()
                } else {
                    ""
                }
                if (text.isEmpty()) {
                    ToolResult(toolCallId = toolCall.id, content = "Clipboard is empty")
                } else {
                    ToolResult(toolCallId = toolCall.id, content = text)
                }
            } catch (e: Exception) {
                ToolResult(toolCallId = toolCall.id, content = "Failed to read clipboard: ${e.message}", isError = true)
            }
        }
    }

    private suspend fun writeClipboard(toolCall: ToolCall): ToolResult {
        val text = toolCall.arguments.get("text")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: text", isError = true)

        return withContext(Dispatchers.Main) {
            try {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("SoloPi", text)
                clipboard.setPrimaryClip(clip)
                ToolResult(toolCallId = toolCall.id, content = "Successfully wrote to clipboard: ${text.take(100)}${if (text.length > 100) "..." else ""}")
            } catch (e: Exception) {
                ToolResult(toolCallId = toolCall.id, content = "Failed to write to clipboard: ${e.message}", isError = true)
            }
        }
    }
}
