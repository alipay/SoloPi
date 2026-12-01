package com.alipay.pi.skill.builtin

import android.content.Context
import androidx.core.content.ContextCompat
import com.alipay.pi.R
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.requiring
import com.google.gson.JsonArray
import com.google.gson.JsonObject

class PermissionSetupSkill(private val context: Context, private val adb: AdbManager) : Skill {
    override val id = "builtin_permission_setup"
    override val displayName: String get() = ContextCompat.getString(context, R.string.permission_setup_name)
    override val description: String get() = ContextCompat.getString(context, R.string.permission_setup_description)
    override val isEditable = false
    override val isDeletable = false

    override fun getToolDefinitions() = listOf(
        ToolDefinition(STATUS, "Check device permissions and local ADB authorization.", JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject())
            addProperty("additionalProperties", false)
        }),
        ToolDefinition(OPEN, "When the user asks to set up a specific permission, request its settings page in the app. " +
            "The user must grant the permission and restart any blocked operation.", JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("permission", JsonObject().apply {
                    addProperty("type", "string")
                    add("enum", JsonArray().apply {
                        CapabilityPermission.entries.filter { it.supported }.forEach { add(it.key) }
                    })
                })
            })
            add("required", JsonArray().apply { add("permission") })
            addProperty("additionalProperties", false)
        })
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        val connected = adb.isLocalConnected
        return when (toolCall.name) {
            STATUS -> ToolResult(toolCall.id, JsonObject().apply {
                add("permissions", JsonObject().apply {
                    CapabilityPermission.entries.filter { it.supported }.forEach { permission ->
                        addProperty(permission.key, permission.isGranted(context, connected))
                    }
                })
            }.toString())
            OPEN -> {
                val key = toolCall.arguments.get("permission")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val permission = CapabilityPermission.entries.firstOrNull { it.key == key && it.supported }
                    ?: return ToolResult(toolCall.id, "Unknown or unsupported permission", isError = true)
                if (permission.isGranted(context, connected)) {
                    ToolResult(toolCall.id, """{"success":true,"status":"already_granted"}""")
                } else {
                    ToolResult(toolCall.id, "Open the requested permission settings in SoloPiHarness to continue.")
                        .requiring(permission)
                }
            }
            else -> ToolResult(toolCall.id, "Unknown permission setup tool", isError = true)
        }
    }

    companion object {
        const val STATUS = "get_permission_status"
        const val OPEN = "open_permission_settings"
    }
}
