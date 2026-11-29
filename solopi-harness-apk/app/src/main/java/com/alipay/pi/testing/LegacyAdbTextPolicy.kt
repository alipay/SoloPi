package com.alipay.pi.testing

/** Android's shell input has limited character support; reject others before changing the field. */
internal object LegacyAdbTextPolicy {
    fun supports(text: String): Boolean = text.length <= 512 && text.all { it in ' '..'~' }

    fun supportsUnicode(text: String): Boolean {
        if (text.length > 512 || '\u0000' in text) return false
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (Character.isHighSurrogate(char)) {
                if (index + 1 >= text.length || !Character.isLowSurrogate(text[index + 1])) return false
                index += 2
            } else {
                if (Character.isLowSurrogate(char)) return false
                index++
            }
        }
        return true
    }

    /** Keep literal %s across separate input invocations; Android reserves it for a space. */
    fun segments(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val result = mutableListOf<String>()
        var start = 0
        while (true) {
            val index = text.indexOf("%s", start)
            if (index < 0) break
            result += text.substring(start, index + 1)
            start = index + 1
        }
        result += text.substring(start)
        return result
    }
}
