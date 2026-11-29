package com.alipay.pi.ui.chat

/** Detect a provider's raw tool-call header in prose without executing it. */
internal fun containsLeakedModelToolCall(text: String, toolNames: Set<String>): Boolean {
    val header = Regex("(?<![A-Za-z0-9_])([A-Za-z_][A-Za-z0-9_]*):[0-9]+<\\|tool_call_argument_begin\\|>")
    var fenced = false
    for (line in text.lineSequence()) {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            fenced = !fenced
            continue
        }
        if (fenced || trimmed.startsWith(">")) continue
        var delimiter: Char? = null
        var escaped = false
        val visible = StringBuilder(line.length)
        for (character in line) {
            if (delimiter != null) {
                if (escaped) escaped = false
                else if (character == '\\') escaped = true
                else if (character == delimiter || (delimiter == '“' && character == '”') ||
                    (delimiter == '‘' && character == '’')) delimiter = null
                visible.append(' ')
            } else if (character in charArrayOf('`', '"', '“', '‘')) {
                delimiter = character
                visible.append(' ')
            } else {
                visible.append(character)
            }
        }
        if (header.findAll(visible).any { it.groupValues[1] in toolNames }) return true
    }
    return false
}
