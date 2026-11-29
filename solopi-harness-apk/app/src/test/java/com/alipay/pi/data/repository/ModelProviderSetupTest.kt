package com.alipay.pi.data.repository

import com.alipay.pi.data.model.ModelApiProtocol
import com.alipay.pi.data.model.ModelProfile
import com.alipay.pi.data.model.ModelProviderPreset
import com.alipay.pi.data.model.OpenAIFunctionCall
import com.alipay.pi.data.model.OpenAIToolCallMsg
import com.alipay.pi.data.model.OpenAIToolMessage
import com.alipay.pi.data.model.OpenAIToolRequest
import com.alipay.pi.ui.chat.ModelToolCallBatch
import com.alipay.pi.ui.chat.StreamEvent
import com.google.gson.Gson
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

class ModelProviderSetupTest {
    @Test
    fun oldProfileKeepsItsApiKeyAndDefaultsToChatCompletions() {
        val old = Gson().fromJson(
            """{"id":"old","baseUrl":"https://example.com/v1","apiKey":"test-key","modelName":"model"}""",
            ModelProfile::class.java
        )
        assertEquals("test-key", old.toModelConfig().apiKey)
        assertEquals(ModelApiProtocol.CHAT_COMPLETIONS, old.toModelConfig().protocol)
    }

    @Test
    fun customProfileShowsTheFullLocalAddress() {
        assertEquals("127.0.0.1", ModelProfile(baseUrl = "http://127.0.0.1:11434/v1").providerName)
        assertEquals("::1", ModelProfile(baseUrl = "http://[::1]:11434/v1").providerName)
        assertEquals("Ollama", ModelProfile(baseUrl = "http://127.0.0.1:11434/v1", providerId = "OLLAMA").providerName)
    }

    @Test
    fun apiPathsRetainVersionAndServicePrefix() {
        assertEquals("https://example.com/models", modelBaseUrl("https://example.com")?.modelEndpoint("models").toString())
        assertEquals("https://example.com/route/v1/chat/completions",
            modelBaseUrl("https://example.com/route/v1/")?.modelEndpoint("chat/completions").toString())
        assertNull(modelBaseUrl("https://username:secret@example.com/v1"))
        assertNull(modelBaseUrl("https://example.com/v1?key=secret"))
    }

    @Test
    fun catalogUsesOnlySupportedOpenCodeGoEndpointsOnTheOriginalOrigin() {
        val catalog = parseModelJsonObject("""
            {"data":[
              {"id":"cl","name":"Claude","api":{"messages":{"base_url":"https://opencode.ai/inference/go/anthropic/v1"}}},
              {"id":"oa","api":{"responses":{"base_url":"https://opencode.ai/inference/go/openai/v1"}}},
              {"id":"offsite","api":{"responses":{"base_url":"https://other.com/inference/go/openai/v1"}}},
              {"id":"other-plan","api":{"messages":{"base_url":"https://opencode.ai/inference/anthropic/v1"}}},
              {"id":"unsupported","api":{"generate-content":{"base_url":"https://opencode.ai/inference/go/google/v1beta"}}},
              {"id":"embedding","type":"embedding","api":{"chat-completions":{"base_url":"https://opencode.ai/inference/go/openai/v1"}}}
            ]}
        """.trimIndent())
        val preset = ModelProviderPreset.OPENCODE_GO
        assertEquals(listOf("cl" to ModelApiProtocol.ANTHROPIC_MESSAGES, "oa" to ModelApiProtocol.RESPONSES),
            parseModelCatalog(catalog, preset, preset.baseUrl.toHttpUrl(), preset.protocol).map { it.id to it.protocol })
    }

    @Test
    fun responsesRequestAndStreamPreserveToolCallAndResultIds() {
        val body = responsesBody(toolRound())
        val input = body.getAsJsonArray("input")
        assertEquals("function_call", input[2].asJsonObject.modelString("type"))
        assertEquals("function_call_output", input[4].asJsonObject.modelString("type"))
        assertEquals("call_a", input[2].asJsonObject.modelString("call_id"))
        assertEquals("call_a", input[4].asJsonObject.modelString("call_id"))

        val stream = """
            data: {"type":"response.output_text.delta","delta":"Checking"}
            data: {"type":"response.function_call_arguments.delta","delta":"{\"old\":"}
            data: {"type":"response.completed","response":{"output":[{"type":"function_call","status":"completed","call_id":"call_a","name":"lookup","arguments":"{}"}]}}
        """.trimIndent()
        val events = mutableListOf<StreamEvent>()
        readResponsesStream(stream.reader().buffered(), Gson(), events::add)
        assertEquals(listOf(StreamEvent.Content("Checking"), StreamEvent.ToolCallDelta(0, "call_a", "lookup", "{}"),
            StreamEvent.Done("tool_calls")), events)
        val batch = ModelToolCallBatch()
        events.filterIsInstance<StreamEvent.ToolCallDelta>().forEach(batch::append)
        assertEquals("call_a", batch.validate("tool_calls").single().message.id)
    }

    @Test
    fun anthropicMergesToolResultsAndRequiresTheStreamToFinish() {
        val body = anthropicBody(toolRound())
        assertEquals("system", body.modelString("system"))
        val messages = body.getAsJsonArray("messages")
        assertEquals(3, messages.size())
        val results = messages[2].asJsonObject.getAsJsonArray("content")
        assertEquals(2, results.size())
        assertEquals("call_a", results[0].asJsonObject.modelString("tool_use_id"))
        assertEquals("call_b", results[1].asJsonObject.modelString("tool_use_id"))

        val stream = """
            data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"call_a","name":"lookup","input":{}}}
            data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"ok\":true}"}}
            data: {"type":"content_block_stop","index":0}
            data: {"type":"message_delta","delta":{"stop_reason":"tool_use"}}
        """.trimIndent()
        val events = mutableListOf<StreamEvent>()
        assertThrows(IOException::class.java) { readAnthropicStream(stream.reader().buffered(), Gson(), events::add) }
        assertTrue(events.isEmpty())
        readAnthropicStream("$stream\ndata: {\"type\":\"message_stop\"}".reader().buffered(), Gson(), events::add)
        assertEquals(listOf(StreamEvent.ToolCallDelta(0, "call_a", "lookup", "{\"ok\":true}"),
            StreamEvent.Done("tool_calls")), events)
    }

    @Test
    fun openRouterCallbackChecksPathStateAndOneTimeChallenge() {
        val attempt = OpenRouterAttempt(12345)
        val url = attempt.authorizationUrl
        val path = requireNotNull(url.queryParameter("callback_url")).toHttpUrl().encodedPath
        val state = requireNotNull(url.queryParameter("state"))
        val challenge = MessageDigest.getInstance("SHA-256").digest(attempt.verifier.toByteArray())
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(challenge), url.queryParameter("code_challenge"))
        assertNotEquals(OpenRouterAttempt(12345).authorizationUrl.queryParameter("state"), state)
        assertEquals(OpenRouterCallback.Code("one-time"), attempt.callback("$path?code=one-time&state=$state"))
        assertEquals(OpenRouterCallback.Denied, attempt.callback("$path?error=denied"))
        assertNull(attempt.callback("$path?code=one-time"))
        assertNull(attempt.callback("$path?code=one-time&state=another"))
        assertNull(attempt.callback("$path?code=one-time&state=$state&state=$state"))
        assertNull(attempt.callback("/other?code=one-time&state=$state"))
    }

    private fun toolRound(): OpenAIToolRequest = OpenAIToolRequest(
        model = "test",
        messages = listOf(
            OpenAIToolMessage("system", "system"),
            OpenAIToolMessage("user", "hello"),
            OpenAIToolMessage("assistant", toolCalls = listOf(
                OpenAIToolCallMsg("call_a", function = OpenAIFunctionCall("lookup", "{}")),
                OpenAIToolCallMsg("call_b", function = OpenAIFunctionCall("lookup", "{}"))
            )),
            OpenAIToolMessage("tool", "output a", toolCallId = "call_a"),
            OpenAIToolMessage("tool", "output b", toolCallId = "call_b")
        )
    )
}
