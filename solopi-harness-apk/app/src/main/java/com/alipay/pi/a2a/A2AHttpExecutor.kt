package com.alipay.pi.a2a

import com.alipay.pi.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Executes bounded A2A requests without exposing credentials to the app-wide HTTP logger. */
@Singleton
class A2AHttpExecutor @Inject constructor(
    okHttpClient: OkHttpClient,
    private val credentialStore: A2ACredentialStore,
    private val accessTokenStore: A2AAccessTokenStore
) {
    companion object {
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val IO_TIMEOUT_SECONDS = 15L
        private const val CALL_TIMEOUT_SECONDS = 20L
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client = okHttpClient.newBuilder().apply {
        interceptors().removeAll { it is HttpLoggingInterceptor }
        networkInterceptors().removeAll { it is HttpLoggingInterceptor }
        followRedirects(false)
        followSslRedirects(false)
        retryOnConnectionFailure(false)
        connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        readTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        writeTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }.build()

    suspend fun postJson(
        agentId: String,
        url: String,
        headers: Map<String, String>,
        requiredScope: String,
        requestId: String,
        json: String,
        developmentBearerOverride: String? = null
    ): String {
        val bytes = json.toByteArray(Charsets.UTF_8)
        A2ASecurityPolicy.requireRequestSize(bytes.size)
        return execute(
            agentId = agentId,
            url = url,
            headers = headers,
            requiredScope = requiredScope,
            requestId = requestId,
            developmentBearerOverride = developmentBearerOverride
        ) { builder -> builder.post(bytes.toRequestBody(jsonMediaType)) }
    }

    suspend fun get(
        agentId: String,
        url: String,
        headers: Map<String, String>,
        requiredScope: String,
        requestId: String,
        developmentBearerOverride: String? = null
    ): String = execute(
        agentId = agentId,
        url = url,
        headers = headers,
        requiredScope = requiredScope,
        requestId = requestId,
        developmentBearerOverride = developmentBearerOverride
    ) { builder -> builder.get() }

    private suspend fun execute(
        agentId: String,
        url: String,
        headers: Map<String, String>,
        requiredScope: String,
        requestId: String,
        developmentBearerOverride: String?,
        configureMethod: (Request.Builder) -> Request.Builder
    ): String = withContext(Dispatchers.IO) {
        val normalizedUrl = A2ASecurityPolicy.validateEndpoint(url, BuildConfig.DEBUG)
        A2ASecurityPolicy.validateHeaders(headers)
        val bearer = resolveBearer(agentId, requiredScope, developmentBearerOverride)
        val requestBuilder = Request.Builder()
            .url(normalizedUrl)
            .header("X-A2A-Request-Id", requestId)
            .header("X-A2A-Timestamp", System.currentTimeMillis().toString())
            .header("X-A2A-Nonce", java.util.UUID.randomUUID().toString())
        headers.forEach { (name, value) -> requestBuilder.header(name, value) }
        bearer?.let { requestBuilder.header("Authorization", "Bearer $it") }

        val request = configureMethod(requestBuilder).build()
        client.newCall(request).execute().use { response ->
            when {
                response.code == 401 || response.code == 403 -> {
                    throw A2ASecurityException(A2ASecurityPolicy.AUTH_REQUIRED)
                }
                response.isRedirect -> throw A2AProtocolException()
                !response.isSuccessful -> throw A2AProtocolException()
            }
            A2ABoundedResponse.readUtf8(response.body)
        }
    }

    private suspend fun resolveBearer(
        agentId: String,
        requiredScope: String,
        developmentBearerOverride: String?
    ): String? {
        val accessToken = agentId.takeIf { it.isNotBlank() }
            ?.let { accessTokenStore.get(it, requiredScope) }
        if (accessToken != null) return accessToken
        if (!BuildConfig.DEBUG) throw A2ASecurityException(A2ASecurityPolicy.AUTH_REQUIRED)

        developmentBearerOverride?.takeIf { it.isNotBlank() }?.let { return it }
        return agentId.takeIf { it.isNotBlank() }
            ?.let { credentialStore.getDevelopmentBearer(it) }
    }
}

internal object A2ABoundedResponse {
    fun readUtf8(body: ResponseBody?): String {
        if (body == null) return ""
        A2ASecurityPolicy.requireResponseSize(body.contentLength())
        val output = ByteArrayOutputStream(
            body.contentLength()
                .takeIf { it in 0..A2ASecurityPolicy.MAX_RESPONSE_BYTES.toLong() }
                ?.toInt()
                ?: 8 * 1024
        )
        body.byteStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val remainingWithSentinel = A2ASecurityPolicy.MAX_RESPONSE_BYTES - total + 1
                val read = input.read(buffer, 0, minOf(buffer.size, remainingWithSentinel))
                if (read < 0) break
                total += read
                A2ASecurityPolicy.requireResponseSize(total.toLong())
                output.write(buffer, 0, read)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }
}

internal class A2AProtocolException : IOException(A2ASecurityPolicy.PROTOCOL_ERROR)
