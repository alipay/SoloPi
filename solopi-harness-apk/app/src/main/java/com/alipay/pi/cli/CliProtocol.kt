package com.alipay.pi.cli

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.alipay.pi.skill.ToolResult

/** Stable machine-readable protocol shared by the Android receiver and desktop CLI. */
object CliProtocol {
    const val VERSION = "1.0"

    fun isSupported(version: String?): Boolean = version == null || version == VERSION

    fun isToolFailure(result: ToolResult): Boolean {
        if (result.isError) return true
        val content = runCatching { JsonParser.parseString(result.content) }.getOrNull()
        val success = content
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.get("success")
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
            ?.asBoolean
        return success == false
    }

    fun success(
        requestId: String,
        status: String = "completed",
        data: JsonElement? = null
    ): JsonObject = JsonObject().apply {
        addProperty("protocolVersion", VERSION)
        addProperty("ok", true)
        addProperty("requestId", requestId)
        // Kept for one protocol generation so existing pi_cli.sh callers continue to work.
        addProperty("request_id", requestId)
        addProperty("status", status)
        if (data != null) add("data", data)
    }

    fun error(
        requestId: String,
        code: String,
        message: String,
        details: JsonElement? = null
    ): JsonObject = JsonObject().apply {
        addProperty("protocolVersion", VERSION)
        addProperty("ok", false)
        addProperty("requestId", requestId)
        addProperty("request_id", requestId)
        addProperty("status", "failed")
        add("error", JsonObject().apply {
            addProperty("code", code)
            addProperty("message", message)
            if (details != null) add("details", details)
        })
    }
}
