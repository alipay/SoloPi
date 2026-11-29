package com.alipay.pi.testing

/** Rejects excessive nesting before passing imported JSON to recursive parsers. */
internal object ImportJsonDepth {
    private const val MAX_DEPTH = 64

    fun isAllowed(json: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (character in json) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    character == '"' -> inString = false
                }
            } else {
                when (character) {
                    '"' -> inString = true
                    '{', '[' -> if (++depth > MAX_DEPTH) return false
                    '}', ']' -> if (--depth < 0) return false
                }
            }
        }
        return depth == 0 && !inString
    }
}
