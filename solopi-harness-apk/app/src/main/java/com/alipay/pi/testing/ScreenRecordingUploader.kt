package com.alipay.pi.testing

import android.os.Build
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Singleton
class ScreenRecordingUploader @Inject constructor(
    private val repository: ScreenRecordingRepository,
    private val settingsRepository: SoloPiSettingsRepository,
    private val client: OkHttpClient,
    private val gson: Gson
) {
    data class UploadResult(
        val statusCode: Int,
        val responseBody: String,
        val responseTruncated: Boolean,
        val uploadedBytes: Int
    )

    suspend fun upload(sessionId: String, urlOverride: String? = null): UploadResult = withContext(Dispatchers.IO) {
        val session = repository.getSession(sessionId) ?: error("Screen recording not found")
        val analysis = session.analysis ?: error("Screen recording has not been analyzed")
        val configuredUrl = urlOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: settingsRepository.settingsFlow.first().recordScreenUploadUrl.trim()
        require(configuredUrl.isNotEmpty()) { "Screen recording upload URL is not configured" }
        val url = validateUploadUrl(configuredUrl)
        val legacyTime = analysis.settledResponseTimeMs ?: analysis.firstResponseTimeMs
        val payloadJson = JsonObject().apply {
            addProperty("schemaVersion", 1)
            add("data", JsonObject().apply {
                if (legacyTime != null) addProperty("time", legacyTime)
                addProperty("title", session.config.name)
                addProperty("recordingId", session.id)
                add("analysis", gson.toJsonTree(analysis))
                add("artifact", JsonObject().apply {
                    session.videoSizeBytes?.let { addProperty("byteSize", it) }
                    session.videoSha256?.let { addProperty("sha256", it) }
                })
            })
            add("model", JsonObject().apply {
                addProperty("manufacturer", Build.MANUFACTURER)
                addProperty("model", Build.MODEL)
                addProperty("sdk", Build.VERSION.SDK_INT)
                addProperty("release", Build.VERSION.RELEASE)
            })
        }
        val payload = gson.toJson(payloadJson).toByteArray(Charsets.UTF_8)
        require(payload.size <= MAX_UPLOAD_BYTES) { "Screen recording analysis exceeds upload limit" }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            val (body, truncated) = readLimitedResponse(response.body?.byteStream())
            check(response.isSuccessful) {
                "Screen recording upload failed with HTTP ${response.code}${body.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}"
            }
            UploadResult(response.code, body, truncated, payload.size)
        }
    }

    companion object {
        private const val MAX_UPLOAD_BYTES = 1024 * 1024
        private const val MAX_RESPONSE_BYTES = 64 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun validateUploadUrl(value: String): HttpUrl {
            val url = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid screen recording upload URL")
            require(url.username.isEmpty() && url.password.isEmpty()) {
                "Screen recording upload URL must not contain user info"
            }
            val loopback = url.host == "localhost" || url.host == "127.0.0.1" || url.host == "::1"
            require(url.isHttps || (url.scheme == "http" && loopback)) {
                "Screen recording upload URL must use HTTPS; loopback HTTP is allowed for development"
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
            return (if (truncated) bytes.copyOf(MAX_RESPONSE_BYTES) else bytes).toString(Charsets.UTF_8) to truncated
        }
    }
}
