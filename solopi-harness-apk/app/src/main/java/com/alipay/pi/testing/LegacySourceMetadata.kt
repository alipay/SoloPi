package com.alipay.pi.testing

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Validated subset of SoloPi's RecordCaseInfo fields that do not exist in the current model. */
internal object LegacySourceMetadata {
    fun fromImport(source: JsonObject): JsonObject? {
        val result = JsonObject()
        for (key in listOf("targetAppLabel", "recordMode", "advanceSettings")) {
            val value = source.get(key)
            when {
                value == null || value.isJsonNull -> result.add(key, JsonNull.INSTANCE)
                value.isJsonPrimitive && value.asJsonPrimitive.isString -> result.addProperty(key, value.asString)
                key == "advanceSettings" && value.isJsonObject -> result.addProperty(key, value.toString())
                else -> return null
            }
        }
        val priority = source.get("priority")?.takeUnless { it.isJsonNull }?.let { value ->
            if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
            runCatching { value.asBigDecimal.intValueExact() }.getOrNull() ?: return null
        } ?: 2
        if (priority !in 0..2) return null
        result.addProperty("priority", priority)
        return result
    }

    fun parseStored(json: String): JsonObject? = runCatching {
        if (!ImportJsonDepth.isAllowed(json)) return null
        val parsed = JsonParser.parseString(json).asJsonObject
        if (parsed.keySet() != setOf("targetAppLabel", "recordMode", "advanceSettings", "priority")) return null
        fromImport(parsed)
    }.getOrNull()
}
