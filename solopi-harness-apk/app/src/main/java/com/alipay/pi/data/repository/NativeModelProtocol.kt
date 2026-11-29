package com.alipay.pi.data.repository

import com.alipay.pi.data.model.ContentPart
import com.alipay.pi.data.model.OpenAIToolMessage
import com.alipay.pi.data.model.OpenAIToolRequest
import com.alipay.pi.ui.chat.StreamEvent
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.BufferedReader
import java.io.IOException

internal fun responsesBody(request: OpenAIToolRequest): JsonObject = jsonObject {
    addProperty("model", request.model)
    addProperty("stream", true)
    addProperty("store", false)
    addProperty("max_output_tokens", request.maxTokens.coerceAtLeast(16))
    add("input", jsonArray {
        for (message in request.messages) {
            if (message.role == "tool") {
                add(jsonObject {
                    addProperty("type", "function_call_output")
                    addProperty("call_id", message.toolCallId)
                    val parts = message.responsesParts()
                    if (parts.size() > 0) add("output", parts) else addProperty("output", message.content.orEmpty())
                })
                continue
            }
            val parts = message.responsesParts()
            if (parts.size() > 0 || !message.content.isNullOrEmpty()) {
                add(jsonObject {
                    addProperty("role", message.role)
                    if (parts.size() > 0) add("content", parts) else addProperty("content", message.content)
                })
            }
            for (call in message.toolCalls.orEmpty()) {
                add(jsonObject {
                    addProperty("type", "function_call")
                    addProperty("call_id", call.id)
                    addProperty("name", call.function.name)
                    addProperty("arguments", call.function.arguments)
                })
            }
        }
    })
    request.tools?.let { tools ->
        add("tools", jsonArray {
            tools.forEach { tool ->
                add(jsonObject {
                    addProperty("type", "function")
                    addProperty("name", tool.function.name)
                    addProperty("description", tool.function.description)
                    add("parameters", tool.function.parameters)
                    addProperty("strict", false)
                })
            }
        })
    }
}

private fun OpenAIToolMessage.responsesParts(): JsonArray = jsonArray {
    for (part in contentParts.orEmpty()) {
        add(jsonObject {
            when (part) {
                is ContentPart.TextPart -> {
                    addProperty("type", "input_text")
                    addProperty("text", part.text)
                }
                is ContentPart.ImageUrlPart -> {
                    addProperty("type", "input_image")
                    addProperty("image_url", part.imageUrl.url)
                }
                is ContentPart.DocumentPart -> {
                    addProperty("type", "input_file")
                    val data = part.imageUrl.url
                    if (data.startsWith("data:")) {
                        addProperty("filename", if (data.startsWith("data:application/pdf;")) "attachment.pdf" else "attachment")
                        addProperty("file_data", data)
                    } else {
                        addProperty("file_url", data)
                    }
                }
            }
        })
    }
}

internal fun anthropicBody(request: OpenAIToolRequest): JsonObject = jsonObject {
    addProperty("model", request.model)
    addProperty("stream", true)
    addProperty("max_tokens", request.maxTokens)
    // Current Claude models may reject sampling parameters, so use the service default.
    val system = request.messages.filter { it.role == "system" || it.role == "developer" }
        .mapNotNull { it.content }.joinToString("\n\n")
    if (system.isNotBlank()) addProperty("system", system)
    val messages = JsonArray()
    var previousRole: String? = null
    var previousParts = JsonArray()
    for (message in request.messages) {
        if (message.role == "system" || message.role == "developer") continue
        val role = if (message.role == "assistant") "assistant" else "user"
        val parts = message.anthropicParts()
        if (parts.isEmpty) continue
        if (role == previousRole) {
            previousParts.addAll(parts)
        } else {
            messages.add(jsonObject {
                addProperty("role", role)
                add("content", parts)
            })
            previousRole = role
            previousParts = parts
        }
    }
    add("messages", messages)
    request.tools?.let { tools ->
        add("tools", jsonArray {
            tools.forEach { tool ->
                add(jsonObject {
                    addProperty("name", tool.function.name)
                    addProperty("description", tool.function.description)
                    add("input_schema", tool.function.parameters)
                })
            }
        })
    }
}

private fun OpenAIToolMessage.anthropicParts(): JsonArray {
    val parts = jsonArray {
        content?.takeIf { it.isNotBlank() }?.let { add(anthropicText(it)) }
        for (part in contentParts.orEmpty()) {
            add(when (part) {
                is ContentPart.TextPart -> anthropicText(part.text)
                is ContentPart.ImageUrlPart -> anthropicMedia("image", part.imageUrl.url)
                is ContentPart.DocumentPart -> anthropicMedia("document", part.imageUrl.url)
            })
        }
    }
    if (role == "tool") return jsonArray {
        add(jsonObject {
            addProperty("type", "tool_result")
            addProperty("tool_use_id", toolCallId)
            if (!parts.isEmpty) add("content", parts)
        })
    }
    for (call in toolCalls.orEmpty()) {
        parts.add(jsonObject {
            addProperty("type", "tool_use")
            addProperty("id", call.id)
            addProperty("name", call.function.name)
            add("input", parseModelJsonObject(call.function.arguments))
        })
    }
    return parts
}

private fun anthropicText(text: String): JsonObject = jsonObject {
    addProperty("type", "text")
    addProperty("text", text)
}

private fun anthropicMedia(type: String, url: String): JsonObject = jsonObject {
    addProperty("type", type)
    add("source", jsonObject {
        if (url.startsWith("data:") && url.contains(";base64,")) {
            addProperty("type", "base64")
            addProperty("media_type", url.substringAfter("data:").substringBefore(";base64,"))
            addProperty("data", url.substringAfter(";base64,"))
        } else {
            addProperty("type", "url")
            addProperty("url", url)
        }
    })
}

internal fun readResponsesStream(reader: BufferedReader, gson: Gson, send: (StreamEvent) -> Boolean) {
    readModelSse(reader) { data ->
        val item = parseModelJsonObject(data, gson)
        when (item.modelString("type")) {
            "response.output_text.delta", "response.refusal.delta" -> emitModelText(item.modelString("delta"), send)
            "response.completed" -> {
                val response = item.objectField("response") ?: throw IOException("Missing completed response")
                val output = response.get("output")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: throw IOException("Missing completed response output")
                var hasTools = false
                for ((index, event) in output.withIndex()) {
                    val call = event.objectOrNull() ?: throw IOException("Invalid response output")
                    if (call.modelString("type") != "function_call") continue
                    if (call.modelString("status") != "completed") throw IOException("Model tool call did not complete")
                    hasTools = true
                    if (!send(StreamEvent.ToolCallDelta(index, call.modelString("call_id"), call.modelString("name"),
                            call.modelString("arguments")))) return@readModelSse false
                }
                send(StreamEvent.Done(if (hasTools) "tool_calls" else "stop"))
                false
            }
            "response.incomplete" -> throw IOException("Model response did not complete")
            "error", "response.failed" -> throw IOException("Model provider returned an error")
            else -> true
        }
    }
}

internal fun readAnthropicStream(reader: BufferedReader, gson: Gson, send: (StreamEvent) -> Boolean) {
    val tools = sortedMapOf<Int, AnthropicTool>()
    var stopReason: String? = null
    readModelSse(reader) { data ->
        val item = parseModelJsonObject(data, gson)
        when (item.modelString("type")) {
            "content_block_start" -> {
                val block = item.objectField("content_block") ?: throw IOException("Missing content block")
                when (block.modelString("type")) {
                    "tool_use" -> {
                        val tool = AnthropicTool(block.modelString("id"), block.modelString("name"), block.objectField("input"))
                        if (tools.put(item.blockIndex(), tool) != null) throw IOException("Repeated tool block")
                        true
                    }
                    "text" -> emitModelText(block.modelString("text"), send)
                    else -> true
                }
            }
            "content_block_delta" -> {
                val delta = item.objectField("delta") ?: throw IOException("Missing content delta")
                when (delta.modelString("type")) {
                    "text_delta" -> emitModelText(delta.modelString("text"), send)
                    "input_json_delta" -> {
                        val tool = tools[item.blockIndex()] ?: throw IOException("Missing tool block")
                        if (tool.completed) throw IOException("Tool delta after completion")
                        tool.partial.append(delta.modelString("partial_json") ?: throw IOException("Missing tool argument delta"))
                        if (tool.partial.length > 1_048_576) throw IOException("Model tool arguments are too large")
                        true
                    }
                    else -> true
                }
            }
            "content_block_stop" -> {
                tools[item.blockIndex()]?.completed = true
                true
            }
            "message_delta" -> {
                stopReason = item.objectField("delta")?.modelString("stop_reason") ?: stopReason
                true
            }
            "message_stop" -> {
                when (stopReason) {
                    "tool_use" -> {
                        if (tools.isEmpty() || tools.values.any { !it.completed }) throw IOException("Model tool calls did not complete")
                        for ((index, tool) in tools) {
                            val arguments = tool.partial.takeIf { it.isNotEmpty() }?.toString() ?: tool.initial?.toString()
                            if (!send(StreamEvent.ToolCallDelta(index, tool.id, tool.name, arguments))) return@readModelSse false
                        }
                        send(StreamEvent.Done("tool_calls"))
                    }
                    "end_turn", "stop_sequence" -> {
                        if (tools.isNotEmpty()) throw IOException("Model tool calls did not complete")
                        send(StreamEvent.Done("stop"))
                    }
                    else -> throw IOException("Model response did not complete")
                }
                false
            }
            "error" -> throw IOException("Model provider returned an error")
            else -> true
        }
    }
}

private data class AnthropicTool(
    val id: String?,
    val name: String?,
    val initial: JsonObject?,
    val partial: StringBuilder = StringBuilder(),
    var completed: Boolean = false
)

private fun JsonObject.blockIndex(): Int = get("index")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
    ?.asString?.toIntOrNull()?.takeIf { it >= 0 } ?: throw IOException("Invalid content block index")

private fun emitModelText(text: String?, send: (StreamEvent) -> Boolean): Boolean =
    text.isNullOrEmpty() || send(StreamEvent.Content(text))

internal inline fun jsonObject(build: JsonObject.() -> Unit): JsonObject = JsonObject().apply(build)
private inline fun jsonArray(build: JsonArray.() -> Unit): JsonArray = JsonArray().apply(build)
