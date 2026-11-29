package com.alipay.pi.testing

import com.google.gson.JsonParser
import java.net.InetAddress
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

@Singleton
class ReplayRemoteParameterLoader @Inject constructor(
    private val client: OkHttpClient
) {
    private val directClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun load(url: String): Map<String, String> = withContext(Dispatchers.IO) {
        val parsed = validateUrl(url)
        directClient.newCall(Request.Builder().url(parsed).get().build()).execute().use { response ->
            require(response.code !in 300..399) { "Parameter endpoint redirects are not allowed" }
            check(response.isSuccessful) { "Parameter endpoint returned HTTP ${response.code}" }
            val body = response.body ?: error("Parameter endpoint returned an empty body")
            body.contentLength().takeIf { it >= 0 }?.let {
                require(it <= MAX_RESPONSE_BYTES) { "Parameter response exceeds $MAX_RESPONSE_BYTES bytes" }
            }
            val bytes = readBounded(body.source())
            parseObject(bytes.toString(Charsets.UTF_8))
        }
    }

    internal fun validateUrl(value: String): HttpUrl = validateParameterUrl(value)

    internal companion object {
        fun validateParameterUrl(value: String): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid parameter URL")
        require(url.scheme == "https" || (url.scheme == "http" && isLoopback(url.host))) {
            "Parameter URL must use HTTPS or loopback HTTP"
        }
        return url
        }

        private fun isLoopback(host: String): Boolean = runCatching {
            host.equals("localhost", ignoreCase = true) || InetAddress.getByName(host).isLoopbackAddress
        }.getOrDefault(false)

        const val MAX_RESPONSE_BYTES = 256 * 1024
        const val MAX_FIELDS = 100
        const val MAX_VALUE_CHARS = 4_096
        val VARIABLE_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    }

    internal fun parseObject(json: String): Map<String, String> {
        val root = runCatching { JsonParser.parseString(json) }.getOrElse {
            throw IllegalArgumentException("Parameter response is not valid JSON", it)
        }
        require(root.isJsonObject) { "Parameter response must be a JSON object" }
        require(root.asJsonObject.size() <= MAX_FIELDS) { "Parameter response exceeds $MAX_FIELDS fields" }
        return root.asJsonObject.entrySet().associate { (key, value) ->
            require(VARIABLE_NAME.matches(key)) { "Invalid parameter name: $key" }
            require(value.isJsonPrimitive) { "Parameter '$key' must be a primitive value" }
            val text = value.asString
            require(text.length <= MAX_VALUE_CHARS) { "Parameter '$key' exceeds $MAX_VALUE_CHARS characters" }
            key to text
        }
    }

    private fun readBounded(source: okio.BufferedSource): ByteArray {
        val buffer = Buffer()
        var total = 0L
        while (true) {
            val remaining = MAX_RESPONSE_BYTES + 1L - total
            if (remaining <= 0L) break
            val read = source.read(buffer, minOf(8_192L, remaining))
            if (read == -1L) break
            total += read
        }
        require(total <= MAX_RESPONSE_BYTES) { "Parameter response exceeds $MAX_RESPONSE_BYTES bytes" }
        return buffer.readByteArray()
    }

}
