package com.alipay.pi.data.repository

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.data.model.*
import com.alipay.pi.ui.chat.StreamEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ChatRepository @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val gson: Gson,
    private val attachmentStorage: AttachmentStorage
) {
    companion object {
        private const val TAG = "ChatRepository"
    }

    /**
     * Load attachment as base64 data URI for API transmission.
     * Supports both file path (new) and legacy base64 storage.
     */
    private suspend fun loadAttachmentBase64(attachment: com.alipay.pi.data.model.MessageAttachment): String? {
        // Try file path first (new architecture)
        if (attachment.uri.startsWith("/")) {
            return attachmentStorage.loadImageAsBase64(attachment)
        }
        // Fall back to legacy base64 stored in the attachment
        if (!attachment.base64.isNullOrBlank()) {
            return attachment.base64
        }
        return null
    }

    private val providerClient = okHttpClient.newBuilder().followRedirects(false).build()

    /**
     * Send chat with tools support (function calling).
     * Emits StreamEvent for content chunks, tool call deltas, and completion.
     */
    fun streamChatWithTools(
        config: ModelConfig,
        messages: List<ChatMessage>,
        tools: List<OpenAIToolDef>?,
        strict: Boolean = false,
        sessionId: String? = null
    ): Flow<StreamEvent> = callbackFlow {
        // Pre-load all attachment base64 data
        val messagesWithLoadedAttachments = messages.map { msg ->
            val loadedAttachments = msg.attachments?.map { att ->
                if (att.type == "image" && att.base64 == null && att.uri.startsWith("/")) {
                    // Load base64 from file path
                    val base64 = attachmentStorage.loadImageAsBase64(att)
                    att.copy(base64 = base64)
                } else {
                    att
                }
            }
            msg.copy(attachments = loadedAttachments)
        }

        val apiMessages = messagesWithLoadedAttachments.map { msg ->
            when (msg.role) {
                "tool" -> {
                    // If tool message has screenshot attachments, send as multimodal contentParts
                    // so the LLM can "see" the screenshot and analyze it
                    val screenshotAttachments = msg.attachments?.filter { it.type == "image" && !it.base64.isNullOrBlank() }
                    if (!screenshotAttachments.isNullOrEmpty()) {
                        val contentParts = mutableListOf<ContentPart>()
                        // Add text part (tool result summary, without the raw base64)
                        val textContent = msg.content.replace(Regex("data:image/[^;]+;base64,[A-Za-z0-9+/=]+"), "[screenshot]")
                        contentParts.add(ContentPart.TextPart(text = textContent))
                        // Add screenshot image parts
                        for (att in screenshotAttachments) {
                            contentParts.add(ContentPart.ImageUrlPart(
                                imageUrl = ImageUrl(url = att.base64!!)
                            ))
                        }
                        OpenAIToolMessage(
                            role = msg.role,
                            toolCallId = msg.toolCallId,
                            contentParts = contentParts
                        )
                    } else {
                        OpenAIToolMessage(
                            role = msg.role,
                            content = msg.content,
                            toolCallId = msg.toolCallId
                        )
                    }
                }
                "assistant" -> OpenAIToolMessage(
                    role = msg.role,
                    content = assistantContentForApi(msg).ifBlank { null },
                    toolCalls = msg.toolCalls
                )
                "user" -> {
                    // If user message has attachments, use multimodal content array
                    val imageAttachments = msg.attachments?.filter { it.type == "image" && !it.base64.isNullOrBlank() }
                    val docAttachments = msg.attachments?.filter { it.type == "document" && !it.base64.isNullOrBlank() }
                    val hasAttachments = !imageAttachments.isNullOrEmpty() || !docAttachments.isNullOrEmpty()
                    if (hasAttachments) {
                        val contentParts = mutableListOf<ContentPart>()
                        // Add text part first
                        if (msg.content.isNotBlank()) {
                            contentParts.add(ContentPart.TextPart(text = msg.content))
                        }
                        // Add image parts
                        for (att in imageAttachments.orEmpty()) {
                            contentParts.add(ContentPart.ImageUrlPart(
                                imageUrl = ImageUrl(url = att.base64!!)
                            ))
                        }
                        // Add document parts (sent as image_url with base64 data URI for compatibility)
                        for (att in docAttachments.orEmpty()) {
                            contentParts.add(ContentPart.DocumentPart(
                                imageUrl = ImageUrl(url = att.base64!!)
                            ))
                        }
                        OpenAIToolMessage(role = msg.role, contentParts = contentParts)
                    } else {
                        OpenAIToolMessage(role = msg.role, content = msg.content)
                    }
                }
                else -> OpenAIToolMessage(role = msg.role, content = msg.content)
            }
        }
        val request = OpenAIToolRequest(
            model = config.modelName,
            messages = apiMessages,
            tools = if (tools.isNullOrEmpty()) null else tools,
            stream = true,
            maxTokens = config.maxTokens,
            temperature = config.temperature
        )

        val (path, jsonBody) = when (config.protocol) {
            ModelApiProtocol.CHAT_COMPLETIONS -> "chat/completions" to buildJsonForRequest(request, apiMessages)
            ModelApiProtocol.RESPONSES -> "responses" to gson.toJson(responsesBody(request))
            ModelApiProtocol.ANTHROPIC_MESSAGES -> "messages" to gson.toJson(anthropicBody(request))
        }
        val endpoint = modelBaseUrl(config.baseUrl)?.modelEndpoint(path) ?: throw IOException("Invalid model API URL")
        val httpRequest = Request.Builder()
            .url(endpoint)
            .apply {
                modelAuthorization(config.protocol, config.apiKey, endpoint.host)
                if (endpoint.host == "opencode.ai" && endpoint.isHttps && endpoint.port == 443 &&
                    endpoint.encodedPath.startsWith("/inference/go/")) {
                    // Retain the caller's conversation ID across turns, without sending user text as a header.
                    val session = sessionId ?: UUID.randomUUID().toString()
                    header("x-opencode-session", "ses_${UUID.nameUUIDFromBytes(session.toByteArray(Charsets.UTF_8))}")
                }
            }
            .header("Accept", "text/event-stream, application/json")
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
            .build()

        val client = if (config.providerId == null && config.protocol == ModelApiProtocol.CHAT_COMPLETIONS) {
            okHttpClient
        } else {
            providerClient
        }
        val call = client.newCall(httpRequest)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                if (call.isCanceled()) return
                Log.e(TAG, "Model network failure: ${e.javaClass.simpleName}")
                trySendBlocking(StreamEvent.Error("Model network error"))
                close()
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!response.isSuccessful) {
                            Log.e(TAG, "HTTP ${response.code}")
                            trySendBlocking(StreamEvent.Error("HTTP ${response.code}"))
                        } else {
                            val body = response.body ?: throw java.io.IOException("Empty response body")
                            BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                                val send: (StreamEvent) -> Boolean = { trySendBlocking(it).isSuccess }
                                when (config.protocol) {
                                    ModelApiProtocol.CHAT_COMPLETIONS -> readToolStream(reader, gson, send, strict) {
                                        Log.w(TAG, "Failed to parse SSE chunk")
                                    }
                                    ModelApiProtocol.RESPONSES -> readResponsesStream(reader, gson, send)
                                    ModelApiProtocol.ANTHROPIC_MESSAGES -> readAnthropicStream(reader, gson, send)
                                }
                            }
                        }
                        close()
                    } catch (e: Exception) {
                        if (!call.isCanceled()) {
                            Log.e(TAG, "Error reading model stream: ${e.javaClass.simpleName}")
                            trySendBlocking(StreamEvent.Error("Model stream error"))
                            close()
                        }
                    }
                }
            }
        })

        awaitClose { call.cancel() }
    }.flowOn(Dispatchers.IO)

    /**
     * Simple streaming without tools (backward compat).
     */
    fun streamChat(config: ModelConfig, messages: List<ChatMessage>): Flow<String> =
        streamChatWithTools(config, messages, tools = null, strict = true).transform { event ->
            when (event) {
                is StreamEvent.Content -> emit(event.text)
                is StreamEvent.Error -> throw IOException(event.message)
                is StreamEvent.ToolCallDelta -> throw IOException("Unexpected model tool call")
                is StreamEvent.Done -> check(event.reason == null || event.reason == "stop") {
                    "Model reply did not complete"
                }
            }
        }

    /**
     * Build JSON string for the API request, handling multimodal contentParts.
     * When a message has contentParts (images), the "content" field should be a JSON array
     * instead of a string. Gson's default serialization doesn't handle this, so we manually
     * construct the JSON using JsonElement manipulation.
     */
    private fun buildJsonForRequest(request: OpenAIToolRequest, apiMessages: List<OpenAIToolMessage>): String {
        val requestJson = gson.toJsonTree(request).asJsonObject

        // Check if any message has contentParts that need special handling
        val hasContentParts = apiMessages.any { !it.contentParts.isNullOrEmpty() }
        if (!hasContentParts) {
            return gson.toJson(requestJson)
        }

        // Re-serialize the messages array with contentParts support
        val messagesArray = requestJson.getAsJsonArray("messages")
        if (messagesArray != null) {
            for (i in apiMessages.indices) {
                val msg = apiMessages[i]
                if (!msg.contentParts.isNullOrEmpty()) {
                    val msgObj = messagesArray[i].asJsonObject
                    // Remove the string content and replace with array
                    msgObj.remove("content")
                    val contentArray = JsonArray()
                    for (part in msg.contentParts) {
                        when (part) {
                            is ContentPart.TextPart -> {
                                val textObj = JsonObject()
                                textObj.addProperty("type", "text")
                                textObj.addProperty("text", part.text)
                                contentArray.add(textObj)
                            }
                            is ContentPart.ImageUrlPart -> {
                                val imgObj = JsonObject()
                                imgObj.addProperty("type", "image_url")
                                val imageUrlObj = JsonObject()
                                imageUrlObj.addProperty("url", part.imageUrl.url)
                                imgObj.add("image_url", imageUrlObj)
                                contentArray.add(imgObj)
                            }
                            is ContentPart.DocumentPart -> {
                                // Documents are sent as image_url with base64 data URI
                                // for compatibility with models that support document inputs
                                val docObj = JsonObject()
                                docObj.addProperty("type", "image_url")
                                val imageUrlObj = JsonObject()
                                imageUrlObj.addProperty("url", part.imageUrl.url)
                                docObj.add("image_url", imageUrlObj)
                                contentArray.add(docObj)
                            }
                        }
                    }
                    msgObj.add("content", contentArray)
                }
            }
        }

        return gson.toJson(requestJson)
    }
}

/** Reads in wire order, stopping immediately when the consumer closes. */
internal fun readToolStream(
    reader: BufferedReader,
    gson: Gson,
    send: (StreamEvent) -> Boolean,
    strict: Boolean = false,
    onMalformed: (Exception) -> Unit = {}
) {
    fun dispatch(data: String): Boolean {
        if (data == "[DONE]") {
            send(StreamEvent.Done(null))
            return false
        }
        val chunk = try {
            val json = parseModelJsonObject(data, gson)
            if (json.has("error")) throw IOException("Model provider returned an error")
            gson.fromJson(json, OpenAIStreamChunkWithTools::class.java)
        } catch (e: Exception) {
            // Provider errors must never be mistaken for ignorable metadata.
            if (e is IOException && e.message == "Model provider returned an error") throw e
            if (strict) throw IOException("Malformed model stream chunk")
            onMalformed(e)
            return true
        }
        val choices = chunk.choices
        if (choices == null) {
            if (strict) throw IOException("Malformed model stream chunk")
            return true
        }
        val choice = choices.firstOrNull() ?: return true // A usage-only chunk has no choices.
        val delta = choice.delta
        val content = delta?.content
        if (!content.isNullOrEmpty() && !send(StreamEvent.Content(content))) return false
        delta?.toolCalls?.forEach { call ->
            if (!send(StreamEvent.ToolCallDelta(
                    index = call.index ?: 0,
                    id = call.id,
                    name = call.function?.name,
                    arguments = call.function?.arguments
                ))) return false
        }
        if (choice.finishReason != null) {
            send(StreamEvent.Done(choice.finishReason))
            return false
        }
        return true
    }

    readModelSse(reader, ::dispatch)
}

internal fun readModelSse(reader: BufferedReader, dispatch: (String) -> Boolean) {
    val pendingData = StringBuilder()
    while (true) {
        val line = reader.readLine() ?: run {
            if (pendingData.isNotEmpty() && !dispatch(pendingData.toString())) return
            throw IOException("Model stream ended before completion")
        }
        if (line.isEmpty()) {
            if (pendingData.isNotEmpty()) {
                val data = pendingData.toString()
                pendingData.setLength(0)
                if (!dispatch(data)) return
            }
            continue
        }
        if (!line.startsWith("data:", ignoreCase = true)) continue
        val data = line.substring(5).removePrefix(" ")
        if (data.isEmpty()) continue
        if (data.trim() == "[DONE]" && pendingData.isNotEmpty()) {
            throw IOException("Malformed model stream chunk before completion")
        }
        if (pendingData.isNotEmpty()) pendingData.append('\n')
        pendingData.append(data)
        if (pendingData.length > 1_048_576) throw IOException("Model stream event is too large")
        // Complete JSON lines are also dispatched without a blank separator for legacy APIs.
        // Incomplete objects collect the following data fields as a standard multiline frame.
        if (!hasOpenJsonContainer(pendingData.toString())) {
            val event = pendingData.toString().trim()
            pendingData.setLength(0)
            if (!dispatch(event)) return
        }
    }
}
