package com.alipay.pi.workflow

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

enum class SoloPiWorkflowAction(val wireName: String) {
    RECORD("record"),
    REPLAY("replay"),
    PERFORMANCE("performance"),
    CONFIG("config"),
    STATUS("status"),
    STRESS("stress"),
    SCREEN_RECORD("screen-record"),
    HISTORY("history"),
    VIDEO_ANALYSIS("video-analysis"),
    SCAN("scan"),
    PLUGIN("plugin"),
    HARNESS("harness"),
    AGENT("agent");

    companion object {
        fun fromWireName(value: String): SoloPiWorkflowAction? = entries.firstOrNull { it.wireName == value }
    }
}

data class SoloPiWorkflowRequest(
    val action: SoloPiWorkflowAction,
    val parameters: Map<String, String>,
    val originalUri: String
)

object SoloPiWorkflowUri {
    const val SCHEME = "solopi"
    const val HOST = "startaction"
    private const val MAX_URI_LENGTH = 64 * 1024
    private const val MAX_PARAMETERS = 100
    private const val MAX_KEY_LENGTH = 128
    private const val MAX_VALUE_LENGTH = 10_000
    private val keyPattern = Regex("^[A-Za-z][A-Za-z0-9_]*$")

    fun parse(value: String): SoloPiWorkflowRequest {
        val raw = value.trim()
        require(raw.isNotEmpty()) { "Workflow URI is required" }
        require(raw.length <= MAX_URI_LENGTH) { "Workflow URI exceeds the length limit" }
        val uri = runCatching { URI(raw) }.getOrElse {
            throw IllegalArgumentException("Invalid workflow URI: ${it.message}")
        }
        require(uri.scheme.equals(SCHEME, ignoreCase = true)) { "Workflow URI scheme must be '$SCHEME'" }
        require(uri.host.equals(HOST, ignoreCase = true)) { "Workflow URI host must be '$HOST'" }
        require(uri.rawUserInfo == null && uri.port == -1 && uri.rawFragment == null) {
            "Workflow URI must not contain user info, a port, or a fragment"
        }
        val segments = uri.rawPath.orEmpty().split('/').filter(String::isNotEmpty)
        require(segments.size == 1) { "Workflow URI must contain exactly one action path" }
        val actionName = decode(segments.single())
        val action = SoloPiWorkflowAction.fromWireName(actionName)
            ?: throw IllegalArgumentException("Unsupported SoloPi workflow action: $actionName")
        val parameters = linkedMapOf<String, String>()
        val query = uri.rawQuery
        if (!query.isNullOrEmpty()) {
            val fields = query.split('&')
            require(fields.size <= MAX_PARAMETERS) { "Workflow URI has too many parameters" }
            fields.forEach { field ->
                require(field.isNotEmpty()) { "Workflow URI contains an empty parameter" }
                val split = field.indexOf('=')
                val key = decode(if (split >= 0) field.substring(0, split) else field)
                val parameterValue = decode(if (split >= 0) field.substring(split + 1) else "")
                require(key.length <= MAX_KEY_LENGTH && keyPattern.matches(key)) {
                    "Invalid workflow parameter name: $key"
                }
                require(parameterValue.length <= MAX_VALUE_LENGTH) { "Workflow parameter '$key' is too long" }
                require(parameters.put(key, parameterValue) == null) { "Duplicate workflow parameter: $key" }
            }
        }
        return SoloPiWorkflowRequest(action, parameters, raw)
    }

    fun parseOrNull(value: String): SoloPiWorkflowRequest? = runCatching { parse(value) }.getOrNull()

    private fun decode(value: String): String = runCatching {
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    }.getOrElse { throw IllegalArgumentException("Invalid percent encoding in workflow URI") }
}
