package com.alipay.pi.testing

import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Singleton
class PerformanceSessionUploader @Inject constructor(
    private val repository: PerformanceSessionRepository,
    private val settingsRepository: SoloPiSettingsRepository,
    private val client: OkHttpClient
) {
    data class UploadResult(
        val statusCode: Int,
        val responseBody: String,
        val responseTruncated: Boolean,
        val uploadedBytes: Int
    )

    suspend fun upload(sessionId: String, urlOverride: String? = null): UploadResult = withContext(Dispatchers.IO) {
        val session = repository.getSession(sessionId) ?: error("Performance session not found")
        require(session.status != PerformanceSessionStatus.RUNNING) {
            "Running performance sessions cannot be uploaded"
        }
        val configuredUrl = urlOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: settingsRepository.settingsFlow.first().performanceUploadUrl.trim()
        require(configuredUrl.isNotEmpty()) { "Performance upload URL is not configured" }
        val url = validateUploadUrl(configuredUrl)
        val json = repository.exportSessionJson(sessionId) ?: error("Performance session not found")
        val payload = json.toByteArray(Charsets.UTF_8)
        require(payload.size <= MAX_UPLOAD_BYTES) { "Performance export exceeds 32 MiB upload limit" }

        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            val (body, truncated) = readLimitedResponse(response.body?.byteStream())
            check(response.isSuccessful) {
                "Performance upload failed with HTTP ${response.code}${body.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}"
            }
            UploadResult(
                statusCode = response.code,
                responseBody = body,
                responseTruncated = truncated,
                uploadedBytes = payload.size
            )
        }
    }

    companion object {
        private const val MAX_UPLOAD_BYTES = 32 * 1024 * 1024
        private const val MAX_RESPONSE_BYTES = 64 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun validateUploadUrl(value: String): HttpUrl {
            val url = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid performance upload URL")
            require(url.username.isEmpty() && url.password.isEmpty()) {
                "Performance upload URL must not contain user info"
            }
            val loopback = url.host == "localhost" || url.host == "127.0.0.1" || url.host == "::1"
            require(url.isHttps || (url.scheme == "http" && loopback)) {
                "Performance upload URL must use HTTPS; loopback HTTP is allowed for development"
            }
            return url
        }

        private fun readLimitedResponse(input: java.io.InputStream?): Pair<String, Boolean> {
            if (input == null) return "" to false
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var remaining = MAX_RESPONSE_BYTES + 1
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
            val bytes = output.toByteArray()
            val truncated = bytes.size > MAX_RESPONSE_BYTES
            val visible = if (truncated) bytes.copyOf(MAX_RESPONSE_BYTES) else bytes
            return visible.toString(Charsets.UTF_8) to truncated
        }
    }
}
