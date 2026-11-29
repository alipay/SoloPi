package com.alipay.pi.a2a

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object A2ASecurityPolicy {
    const val INSECURE_ENDPOINT = "A2A_INSECURE_ENDPOINT"
    const val INVALID_ENDPOINT = "A2A_INVALID_ENDPOINT"
    const val SENSITIVE_HEADER = "A2A_SENSITIVE_HEADER"
    const val REQUEST_TOO_LARGE = "A2A_REQUEST_TOO_LARGE"
    const val RESPONSE_TOO_LARGE = "A2A_RESPONSE_TOO_LARGE"
    const val AUTH_REQUIRED = "A2A_AUTH_REQUIRED"
    const val DEVELOPMENT_CREDENTIAL_DISABLED = "A2A_DEVELOPMENT_CREDENTIAL_DISABLED"
    const val NETWORK_ERROR = "A2A_NETWORK_ERROR"
    const val PROTOCOL_ERROR = "A2A_PROTOCOL_ERROR"

    const val MAX_REQUEST_BYTES = 256 * 1024
    const val MAX_RESPONSE_BYTES = 512 * 1024
    const val MAX_CUSTOM_HEADERS = 16
    const val MAX_HEADER_NAME_LENGTH = 256
    const val MAX_HEADER_VALUE_LENGTH = 8 * 1024

    private val headerNamePattern = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")

    private val sensitiveHeaders = setOf(
        "authorization",
        "proxy-authorization",
        "host",
        "content-length",
        "connection",
        "cookie",
        "set-cookie",
        "transfer-encoding"
    )

    fun validateEndpoint(url: String, isDebug: Boolean): String {
        val parsed = url.trim().toHttpUrlOrNull()
            ?: throw A2ASecurityException(INVALID_ENDPOINT)
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null) {
            throw A2ASecurityException(INVALID_ENDPOINT)
        }
        val allowed = parsed.isHttps ||
            (isDebug && parsed.scheme == "http" && isLoopback(parsed.host))
        if (!allowed) throw A2ASecurityException(INSECURE_ENDPOINT)
        return parsed.toString().removeSuffix("/")
    }

    fun validateHeaders(headers: Map<String, String>) {
        if (headers.size > MAX_CUSTOM_HEADERS) {
            throw A2ASecurityException(SENSITIVE_HEADER)
        }
        headers.forEach { (name, value) ->
            val normalized = name.trim().lowercase()
            if (normalized.isBlank() || name.length > MAX_HEADER_NAME_LENGTH ||
                !headerNamePattern.matches(name) || normalized in sensitiveHeaders ||
                normalized.startsWith("x-a2a-") ||
                value.length > MAX_HEADER_VALUE_LENGTH || name.contains('\n') ||
                name.contains('\r') || value.contains('\n') || value.contains('\r')
            ) {
                throw A2ASecurityException(SENSITIVE_HEADER)
            }
        }
    }

    fun sanitizeLegacyHeaders(headers: Map<String, String>): Map<String, String> {
        return headers.filter { (name, value) ->
            val normalized = name.trim().lowercase()
            normalized.isNotBlank() && name.length <= MAX_HEADER_NAME_LENGTH &&
                headerNamePattern.matches(name) && normalized !in sensitiveHeaders &&
                !normalized.startsWith("x-a2a-") &&
                value.length <= MAX_HEADER_VALUE_LENGTH && !name.contains('\n') &&
                !name.contains('\r') && !value.contains('\n') && !value.contains('\r')
        }.entries.take(MAX_CUSTOM_HEADERS).associate { it.toPair() }
    }

    fun requireRequestSize(bytes: Int) {
        if (bytes > MAX_REQUEST_BYTES) throw A2ASecurityException(REQUEST_TOO_LARGE)
    }

    fun requireResponseSize(bytes: Long) {
        if (bytes > MAX_RESPONSE_BYTES) throw A2ASecurityException(RESPONSE_TOO_LARGE)
    }

    private fun isLoopback(host: String): Boolean {
        val normalized = host.lowercase().removePrefix("[").removeSuffix("]")
        if (normalized == "localhost" || normalized == "::1") return true
        val octets = normalized.split('.')
        return octets.size == 4 && octets.first() == "127" && octets.all { octet ->
            octet.toIntOrNull()?.let { it in 0..255 } == true
        }
    }
}

internal class A2ASecurityException(
    val errorCode: String
) : IllegalArgumentException(errorCode)
