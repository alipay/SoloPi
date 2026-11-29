package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** An observation describes the display after dispatch; it does not prove an action changed it. */
internal fun shouldObserveSecondaryAction(name: String, result: ToolResult): Boolean {
    if (name !in setOf("phone_open_app", "phone_click") || result.isError) return false
    return runCatching {
        val json = JsonParser.parseString(result.content).asJsonObject
        json.get("success")?.asBoolean == true && json.get("clicked")?.asBoolean != false
    }.getOrDefault(false)
}

internal fun secondaryObservationFailure(id: String, reason: String): ToolResult =
    ToolResult(id, JsonObject().apply {
        addProperty("success", false)
        addProperty("message", reason)
        addProperty("method", "local_ocr")
    }.toString())

internal fun attachSecondaryObservation(action: ToolResult, observation: ToolResult): ToolResult {
    val actionJson = runCatching { JsonParser.parseString(action.content).asJsonObject }.getOrNull() ?: return action
    val observationJson = if (!observation.isError) {
        runCatching { JsonParser.parseString(observation.content).asJsonObject }.getOrNull()
    } else null
    actionJson.add("post_action_observation", observationJson ?: JsonObject().apply {
        addProperty("success", false)
        addProperty("message", "Post-action OCR unavailable")
    })
    return action.copy(content = actionJson.toString())
}
