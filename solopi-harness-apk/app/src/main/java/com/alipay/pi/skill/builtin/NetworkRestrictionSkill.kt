package com.alipay.pi.skill.builtin

import android.content.Context
import android.content.pm.PackageManager
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.requiring
import com.alipay.pi.testing.NetworkRestrictionController
import com.alipay.pi.testing.NetworkRestrictionService
import com.alipay.pi.testing.NetworkRestrictionState
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay

@Singleton
class NetworkRestrictionSkill @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val controller: NetworkRestrictionController,
    private val gson: Gson,
    private val adb: AdbManager,
) : Skill {
    override val id = "network_restriction"
    override val displayName = "网络环境限制"
    override val description = "通过应用内 ADB 创建有界、自动恢复的设备级离线环境"
    override val isEditable = false
    override val isDeletable = false

    override fun getToolDefinitions(): List<ToolDefinition> = listOf(
        ToolDefinition(
            "start_network_restriction",
            "关闭设备 Wi-Fi 与蜂窝数据以验证目标应用离线行为。影响整台设备，最长 1800 秒，到期自动恢复。",
            objectSchema(
                mapOf(
                    "target_package" to stringProperty("被测应用包名，仅用于验证与证据标识；限制范围为整台设备"),
                    "duration_seconds" to integerProperty("自动恢复时长，默认60秒", 1, NetworkRestrictionController.MAX_DURATION_SECONDS)
                ),
                listOf("target_package")
            )
        ),
        ToolDefinition(
            "stop_network_restriction",
            "立即停止限时离线并恢复启动前启用的网络传输。",
            objectSchema(emptyMap())
        ),
        ToolDefinition(
            "get_network_restriction_status",
            "读取限时离线状态、设备级影响范围、自动恢复时间与恢复是否待处理。",
            objectSchema(emptyMap())
        )
    )

    override suspend fun execute(toolCall: ToolCall): ToolResult = try {
        when (toolCall.name) {
            "start_network_restriction" -> start(toolCall)
            "stop_network_restriction" -> stop(toolCall)
            "get_network_restriction_status" -> result(toolCall, controller.state.value)
            else -> failure(toolCall, "Unknown tool: ${toolCall.name}")
        }
    } catch (error: Exception) {
        failure(toolCall, error.message ?: "Network restriction failed")
    }

    private suspend fun start(toolCall: ToolCall): ToolResult {
        val targetPackage = toolCall.arguments.get("target_package")
            ?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf(String::isNotEmpty)
            ?: return failure(toolCall, "target_package is required")
        if (!PACKAGE_NAME.matches(targetPackage)) return failure(toolCall, "Invalid target_package")
        if (!isInstalled(targetPackage)) return failure(toolCall, "Target app is not installed: $targetPackage")
        val duration = runCatching { toolCall.arguments.get("duration_seconds")?.asInt }.getOrNull() ?: 60
        if (duration !in 1..NetworkRestrictionController.MAX_DURATION_SECONDS) {
            return failure(toolCall, "duration_seconds must be between 1 and ${NetworkRestrictionController.MAX_DURATION_SECONDS}")
        }
        if (!adb.isLocalConnected) {
            return failure(toolCall, "Local ADB is required to start network restriction")
                .requiring(CapabilityPermission.LOCAL_ADB)
        }
        val requestedAt = System.currentTimeMillis()
        NetworkRestrictionService.start(context, targetPackage, duration)
        repeat(120) {
            val state = controller.state.value
            if ((state.startedAtMs ?: 0L) >= requestedAt || state.stopReason == "start_failed") {
                return if (state.active) result(toolCall, state) else failure(toolCall, state.error ?: "Network restriction start failed", state)
            }
            delay(100L)
        }
        return failure(toolCall, "Network restriction start timed out")
    }

    private suspend fun stop(toolCall: ToolCall): ToolResult {
        if (!controller.state.value.active && !controller.state.value.restorePending) {
            return failure(toolCall, "No network restriction is active")
        }
        NetworkRestrictionService.stop(context)
        repeat(300) {
            val state = controller.state.value
            if (!state.active && !state.restorePending) {
                return result(toolCall, state)
            }
            delay(100L)
        }
        return failure(toolCall, "Network restoration timed out", controller.state.value)
    }

    @Suppress("DEPRECATION")
    private fun isInstalled(packageName: String): Boolean = try {
        context.packageManager.getApplicationInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun result(toolCall: ToolCall, state: NetworkRestrictionState) = ToolResult(
        toolCall.id,
        JsonObject().apply {
            addProperty("success", true)
            add("network_restriction", gson.toJsonTree(state))
        }.toString()
    )

    private fun failure(
        toolCall: ToolCall,
        message: String,
        state: NetworkRestrictionState? = null
    ) = ToolResult(
        toolCall.id,
        JsonObject().apply {
            addProperty("success", false)
            addProperty("message", message)
            state?.let { add("network_restriction", gson.toJsonTree(it)) }
        }.toString(),
        isError = true
    )

    private fun objectSchema(properties: Map<String, JsonObject>, required: List<String> = emptyList()) =
        JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply { properties.forEach { (name, schema) -> add(name, schema) } })
            if (required.isNotEmpty()) add("required", JsonArray().apply { required.forEach(::add) })
            addProperty("additionalProperties", false)
        }

    private fun stringProperty(description: String) = JsonObject().apply {
        addProperty("type", "string")
        addProperty("description", description)
    }

    private fun integerProperty(description: String, minimum: Int, maximum: Int) = JsonObject().apply {
        addProperty("type", "integer")
        addProperty("description", description)
        addProperty("minimum", minimum)
        addProperty("maximum", maximum)
    }

    private companion object {
        val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
