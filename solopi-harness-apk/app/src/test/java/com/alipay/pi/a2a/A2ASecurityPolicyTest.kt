package com.alipay.pi.a2a

import com.google.gson.Gson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class A2ASecurityPolicyTest {
    @Test
    fun `release accepts https endpoint`() {
        assertEquals(
            "https://example.com/a2a",
            A2ASecurityPolicy.validateEndpoint("https://example.com/a2a/", isDebug = false)
        )
    }

    @Test
    fun `release rejects loopback http endpoint`() {
        val error = assertThrows(A2ASecurityException::class.java) {
            A2ASecurityPolicy.validateEndpoint("http://127.0.0.1:8765", isDebug = false)
        }
        assertEquals(A2ASecurityPolicy.INSECURE_ENDPOINT, error.errorCode)
    }

    @Test
    fun `debug accepts only loopback http endpoint`() {
        assertEquals(
            "http://localhost:8765",
            A2ASecurityPolicy.validateEndpoint("http://localhost:8765", isDebug = true)
        )
        assertThrows(A2ASecurityException::class.java) {
            A2ASecurityPolicy.validateEndpoint("http://192.168.1.2:8765", isDebug = true)
        }
        assertThrows(A2ASecurityException::class.java) {
            A2ASecurityPolicy.validateEndpoint("http://127.example.com:8765", isDebug = true)
        }
    }

    @Test
    fun `endpoint rejects embedded credentials`() {
        assertThrows(A2ASecurityException::class.java) {
            A2ASecurityPolicy.validateEndpoint("https://user:secret@example.com", isDebug = false)
        }
    }

    @Test
    fun `custom authorization header is rejected case insensitively`() {
        val error = assertThrows(A2ASecurityException::class.java) {
            A2ASecurityPolicy.validateHeaders(mapOf("aUtHoRiZaTiOn" to "secret"))
        }
        assertEquals(A2ASecurityPolicy.SENSITIVE_HEADER, error.errorCode)
    }

    @Test
    fun `reserved metadata and malformed headers are rejected`() {
        listOf("X-A2A-Nonce", "bad header", "Host").forEach { name ->
            assertThrows(A2ASecurityException::class.java) {
                A2ASecurityPolicy.validateHeaders(mapOf(name to "value"))
            }
        }
    }

    @Test
    fun `legacy headers retain only bounded non-sensitive values`() {
        val sanitized = A2ASecurityPolicy.sanitizeLegacyHeaders(
            linkedMapOf(
                "X-Client-Version" to "1",
                "Authorization" to "Bearer secret",
                "X-A2A-Nonce" to "reserved",
                "bad header" to "invalid"
            )
        )
        assertEquals(mapOf("X-Client-Version" to "1"), sanitized)
    }

    @Test
    fun `request and response limits are inclusive`() {
        A2ASecurityPolicy.requireRequestSize(A2ASecurityPolicy.MAX_REQUEST_BYTES)
        A2ASecurityPolicy.requireResponseSize(A2ASecurityPolicy.MAX_RESPONSE_BYTES.toLong())
        assertThrows(A2ASecurityException::class.java) {
            A2ASecurityPolicy.requireRequestSize(A2ASecurityPolicy.MAX_REQUEST_BYTES + 1)
        }
        assertThrows(A2ASecurityException::class.java) {
            A2ASecurityPolicy.requireResponseSize(A2ASecurityPolicy.MAX_RESPONSE_BYTES + 1L)
        }
    }

    @Test
    fun `access token requires scope and expires at refresh window`() {
        val store = A2AAccessTokenStore()
        store.put(
            agentId = "desktop",
            token = "memory-only",
            issuedAtEpochMs = 1_000L,
            expiresAtEpochMs = 11_000L,
            scopes = setOf("task:send")
        )

        assertEquals("memory-only", store.get("desktop", "task:send", nowEpochMs = 8_999L))
        assertNull(store.get("desktop", "task:get", nowEpochMs = 8_999L))
        assertNull(store.get("desktop", "task:send", nowEpochMs = 999L))
        assertNull(store.get("desktop", "task:send", nowEpochMs = 9_000L))
        store.remove("desktop")
        assertNull(store.get("desktop", "task:send", nowEpochMs = 2_000L))
    }

    @Test
    fun `legacy bearer field is not part of endpoint model serialization`() {
        val gson = Gson()
        val config = gson.fromJson(
            """{"agentId":"desktop","name":"Desktop","url":"https://example.com","bearerToken":"secret"}""",
            A2AEndpointConfig::class.java
        )
        val persisted = gson.toJson(config)
        assertFalse(persisted.contains("bearerToken"))
        assertFalse(persisted.contains("secret"))
    }

    @Test
    fun `bounded response rejects declared and streamed overflow`() {
        val mediaType = "application/json".toMediaType()
        val declared = ByteArray(A2ASecurityPolicy.MAX_RESPONSE_BYTES + 1)
            .toResponseBody(mediaType)
        assertThrows(A2ASecurityException::class.java) {
            A2ABoundedResponse.readUtf8(declared)
        }

        val streamed = object : ResponseBody() {
            override fun contentType() = mediaType
            override fun contentLength() = -1L
            override fun source(): BufferedSource = Buffer().write(
                ByteArray(A2ASecurityPolicy.MAX_RESPONSE_BYTES + 1)
            )
        }
        assertThrows(A2ASecurityException::class.java) {
            A2ABoundedResponse.readUtf8(streamed)
        }
    }
}
