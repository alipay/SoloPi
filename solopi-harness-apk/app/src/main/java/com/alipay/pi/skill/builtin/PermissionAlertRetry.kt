package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.delay

/** Only stale_element is produced by the node check before any click is dispatched. */
internal suspend fun retryPermissionAlertBeforeDispatch(
    id: String,
    pause: suspend () -> Unit = { delay(150L) },
    scanAndClick: suspend () -> ToolResult,
): ToolResult {
    repeat(3) { attempt ->
        val result = scanAndClick()
        val stale = !result.isError && runCatching {
            JsonParser.parseString(result.content).asJsonObject.get("code")?.asString == "stale_element"
        }.getOrDefault(false)
        if (!stale) return result
        if (attempt < 2) pause()
    }
    return ToolResult(id, JsonObject().apply {
        addProperty("success", false)
        addProperty("message", "Permission button changed repeatedly before clicking")
        addProperty("method", "legacy")
        addProperty("retryable", false)
    }.toString())
}
