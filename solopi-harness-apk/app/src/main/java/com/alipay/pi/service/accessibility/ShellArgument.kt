package com.alipay.pi.service.accessibility

/** Encodes one argument for a POSIX shell command. */
internal object ShellArgument {
    fun quote(value: String): String {
        require('\u0000' !in value) { "Shell arguments cannot contain NUL" }
        // Code security: preserve the entire value as one shell argument, including embedded quotes.
        return "'" + value.replace("'", "'\\''") + "'"
    }
}
