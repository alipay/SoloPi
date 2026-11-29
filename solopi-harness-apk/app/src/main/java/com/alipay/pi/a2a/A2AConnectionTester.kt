package com.alipay.pi.a2a

import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class A2AConnectionTestResult(
    val success: Boolean,
    val agentId: String = "",
    val agentName: String = "",
    val capabilities: List<String> = emptyList(),
    val error: String = ""
)

/** Tests Agent Card discovery through the same bounded transport used by task execution. */
@Singleton
class A2AConnectionTester @Inject constructor(
    private val httpExecutor: A2AHttpExecutor
) {
    companion object {
        private const val DISCOVERY_SCOPE = "agent:read"
    }

    suspend fun test(
        agentId: String,
        endpoint: String,
        headers: Map<String, String>,
        developmentBearerOverride: String
    ): A2AConnectionTestResult {
        return try {
            val normalized = A2ASecurityPolicy.validateEndpoint(
                endpoint,
                com.alipay.pi.BuildConfig.DEBUG
            )
            val discoveryUrl = normalized.toHttpUrl().newBuilder()
                .query(null)
                .addPathSegments(".well-known/agent.json")
                .build()
                .toString()
            val raw = httpExecutor.get(
                agentId = agentId,
                url = discoveryUrl,
                headers = headers,
                requiredScope = DISCOVERY_SCOPE,
                requestId = UUID.randomUUID().toString(),
                developmentBearerOverride = developmentBearerOverride
            )
            val json = JsonParser.parseString(raw).asJsonObject
            A2AConnectionTestResult(
                success = true,
                agentId = json.get("id")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                agentName = json.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                capabilities = json.get("capabilities")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { value -> value.takeIf { it.isJsonPrimitive }?.asString }
                    ?: emptyList()
            )
        } catch (error: A2ASecurityException) {
            A2AConnectionTestResult(success = false, error = error.errorCode)
        } catch (error: IOException) {
            val code = if (error is A2AProtocolException) {
                A2ASecurityPolicy.PROTOCOL_ERROR
            } else {
                A2ASecurityPolicy.NETWORK_ERROR
            }
            A2AConnectionTestResult(success = false, error = code)
        } catch (_: Exception) {
            A2AConnectionTestResult(success = false, error = A2ASecurityPolicy.PROTOCOL_ERROR)
        }
    }
}
