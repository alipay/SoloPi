package com.alipay.pi.data.repository

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader

/** Parse the complete JSON object without Gson's default lenient syntax or trailing data. */
internal fun parseModelJsonObject(json: String, gson: Gson = Gson()): JsonObject {
    try {
        JsonReader(StringReader(json)).use { reader ->
            reader.isLenient = false
            val element = gson.getAdapter(JsonElement::class.java).read(reader)
            if (element == null || !element.isJsonObject || reader.peek() != JsonToken.END_DOCUMENT) {
                throw IOException("Expected a complete model JSON object")
            }
            return element.asJsonObject
        }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException("Expected a complete model JSON object", e)
    }
}

/** True while a JSON object/array may continue in another SSE data field. */
internal fun hasOpenJsonContainer(json: String): Boolean {
    var depth = 0
    var quoted = false
    var escaped = false
    for (character in json) {
        if (quoted) {
            when {
                escaped -> escaped = false
                character == '\\' -> escaped = true
                character == '"' -> quoted = false
            }
        } else {
            when (character) {
                '"' -> quoted = true
                '{', '[' -> depth++
                '}', ']' -> depth--
            }
        }
    }
    return depth > 0
}
