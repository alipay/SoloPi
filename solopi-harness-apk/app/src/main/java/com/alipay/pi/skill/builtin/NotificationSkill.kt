package com.alipay.pi.skill.builtin

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.alipay.pi.service.permission.CapabilityPermission
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.requiring
import com.alipay.pi.skill.requiringIfMissing

/**
 * Built-in skill: Send Android notifications.
 * Allows the AI to push notifications to the user.
 */
class NotificationSkill(private val context: Context) : Skill {
    override val id = "builtin_notification"
    override val displayName = "通知推送"
    override val description = "向用户发送 Android 系统通知，包含标题和正文。用于任务完成提醒、异步结果通知等需要引起用户注意的场景。"

    companion object {
        private const val CHANNEL_ID = CapabilityPermission.ASSISTANT_NOTIFICATION_CHANNEL
        private const val CHANNEL_NAME = "AI Notifications"
        private var notificationId = 1000
    }

    init {
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications sent by SoloPi AI assistant"
            }
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    override fun getToolDefinitions(): List<ToolDefinition> {
        val params = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("title", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "通知标题")
                })
                add("message", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "通知正文内容")
                })
            })
            add("required", JsonArray().apply {
                add("title")
                add("message")
            })
        }

        return listOf(
            ToolDefinition(
                name = "send_notification",
                description = "向用户发送一条 Android 通知，包含标题和内容",
                parameters = params
            )
        )
    }

    override suspend fun execute(toolCall: ToolCall): ToolResult {
        return when (toolCall.name) {
            "send_notification" -> sendNotification(toolCall)
            else -> ToolResult(toolCall.id, "Unknown tool: ${toolCall.name}", isError = true)
        }
    }

    private fun sendNotification(toolCall: ToolCall): ToolResult {
        val title = toolCall.arguments.get("title")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: title", isError = true)
        val message = toolCall.arguments.get("message")?.asString
            ?: return ToolResult(toolCall.id, "Missing required parameter: message", isError = true)

        val permission = CapabilityPermission.POST_NOTIFICATIONS
        if (!permission.isGranted(context)) {
            return ToolResult(toolCall.id, "SoloPiHarness notification delivery is disabled", isError = true)
                .requiring(permission)
        }
        return try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()

            val id = notificationId++
            notificationManager.notify(id, notification)
            ToolResult(toolCallId = toolCall.id, content = "Notification sent successfully. Title: $title")
        } catch (e: Exception) {
            val failure = ToolResult(toolCallId = toolCall.id, content = "Failed to send notification: ${e.message}", isError = true)
            if (e is SecurityException) failure.requiringIfMissing(permission, context) else failure
        }
    }
}
