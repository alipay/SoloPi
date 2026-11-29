package com.alipay.pi.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.inject.Inject

internal class OpenRouterAuthorization @Inject constructor(client: OkHttpClient) {
    private val http = client.newBuilder().followRedirects(false).callTimeout(20, TimeUnit.SECONDS).build()

    suspend fun authorize(openBrowser: (String) -> Unit): String = withContext(Dispatchers.IO) {
        val codeAndVerifier = withTimeoutOrNull(5 * 60_000L) {
            ServerSocket().use { server ->
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                server.soTimeout = 500
                val attempt = OpenRouterAttempt(server.localPort)
                withContext(Dispatchers.Main.immediate) { openBrowser(attempt.authorizationUrl.toString()) }
                waitForCode(server, attempt) to attempt.verifier
            }
        } ?: throw OpenRouterAuthError.TIMEOUT.asException()
        val (code, verifier) = codeAndVerifier
        val body = jsonObject {
            addProperty("code", code)
            addProperty("code_verifier", verifier)
            addProperty("code_challenge_method", "S256")
        }.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://openrouter.ai/api/v1/auth/keys").post(body).build()
        http.readModelResponse(request) { response ->
            if (!response.isSuccessful) throw ModelProviderHttpError(response.code)
            parseModelJsonObject(response.boundedModelBody(32 * 1024)).modelString("key")
                ?.takeIf { it.isNotBlank() } ?: throw OpenRouterAuthError.FAILED.asException()
        }
    }

    private suspend fun waitForCode(server: ServerSocket, attempt: OpenRouterAttempt): String {
        while (true) {
            currentCoroutineContext().ensureActive()
            val socket = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            }
            socket.use {
                val callback = try {
                    socket.soTimeout = 300
                    val requestLine = socket.getInputStream().buffered().readRequestLine()
                    val request = requestLine.split(' ', limit = 3)
                    if (request.size == 3 && request[0] == "GET") attempt.callback(request[1]) else null
                } catch (_: IOException) {
                    null
                }
                val status = if (callback == null) "400 Bad Request" else "200 OK"
                val text = if (callback == null) "Invalid callback." else "Return to SoloPi-AI to continue."
                val reply = "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                    "Content-Length: ${text.length}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n$text"
                runCatching { socket.getOutputStream().write(reply.toByteArray(Charsets.UTF_8)) }
                when (callback) {
                    is OpenRouterCallback.Code -> return callback.value
                    OpenRouterCallback.Denied -> throw OpenRouterAuthError.DENIED.asException()
                    null -> Unit
                }
            }
        }
    }
}

internal class OpenRouterAttempt(port: Int) {
    private val path = "/callback/${randomToken()}"
    private val state = randomToken()
    val verifier: String = randomToken()
    private val address = "http://127.0.0.1:$port"
    private val redirect = "$address$path"
    val authorizationUrl: HttpUrl = "https://openrouter.ai/auth".toHttpUrl().newBuilder()
        .addQueryParameter("callback_url", redirect)
        .addQueryParameter("code_challenge", encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("key_label", "SoloPi-AI")
        .addQueryParameter("state", state)
        .build()

    fun callback(requestTarget: String): OpenRouterCallback? {
        if (requestTarget.substringBefore('?') != path) return null
        val url = "$address$requestTarget".toHttpUrlOrNull() ?: return null
        val states = url.queryParameterValues("state")
        val codes = url.queryParameterValues("code")
        if (codes.isEmpty() && url.queryParameterValues("error").size == 1 &&
            (states.isEmpty() || states == listOf(state))) return OpenRouterCallback.Denied
        if (states != listOf(state) || url.queryParameter("error") != null) return null
        return codes.singleOrNull()?.takeIf { !it.isNullOrBlank() }?.let { OpenRouterCallback.Code(it) }
    }

    private companion object {
        val random = SecureRandom()
        fun randomToken(): String = encode(ByteArray(32).also(random::nextBytes))
        fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

internal sealed interface OpenRouterCallback {
    data class Code(val value: String) : OpenRouterCallback
    data object Denied : OpenRouterCallback
}

internal enum class OpenRouterAuthError {
    DENIED, TIMEOUT, FAILED;

    fun asException() = OpenRouterAuthException(this)
}

internal class OpenRouterAuthException(val error: OpenRouterAuthError) : IOException()

/** Bound both bytes and read time even if another local process connects to the port. */
private fun InputStream.readRequestLine(): String {
    val start = System.nanoTime()
    val line = StringBuilder()
    var requestLine: String? = null
    repeat(16_384) {
        if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(1)) throw SocketTimeoutException()
        when (val byte = read()) {
            -1 -> throw IOException("Incomplete request")
            '\n'.code -> {
                val header = line.toString().trimEnd('\r')
                if (requestLine == null) requestLine = header
                else if (header.isEmpty()) return requireNotNull(requestLine)
                line.setLength(0)
            }
            else -> line.append(byte.toChar())
        }
    }
    throw IOException("Callback request is too large")
}
