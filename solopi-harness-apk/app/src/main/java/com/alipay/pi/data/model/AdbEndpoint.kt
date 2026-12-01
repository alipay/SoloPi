package com.alipay.pi.data.model

data class AdbEndpoint(val host: String, val port: Int) {
    internal val isLoopback: Boolean
        get() = host == "localhost" || host == "127.0.0.1" || host == "::1"

    companion object {
        private const val DEFAULT_PORT = 5555

        fun parse(value: String): AdbEndpoint {
            val raw = value.trim()
            require(raw.isNotEmpty() && raw.length <= 500) { "ADB server is required" }
            val (host, portText) = when {
                raw.startsWith("[") -> {
                    val closing = raw.indexOf(']')
                    require(closing > 1) { "Invalid bracketed ADB server" }
                    val suffix = raw.substring(closing + 1)
                    require(suffix.isEmpty() || suffix.startsWith(":")) { "Invalid ADB server port" }
                    raw.substring(1, closing) to suffix.removePrefix(":").takeIf { it.isNotBlank() }
                }
                raw.count { it == ':' } == 1 -> raw.substringBeforeLast(':') to raw.substringAfterLast(':')
                else -> raw to null
            }
            require(host.isNotBlank() && host.none(Char::isWhitespace) && '/' !in host) {
                "Invalid ADB server host"
            }
            val port = portText?.toIntOrNull() ?: if (portText == null) DEFAULT_PORT else null
            require(port != null && port in 1..65535) { "ADB server port must be between 1 and 65535" }
            return AdbEndpoint(host, port)
        }
    }
}
