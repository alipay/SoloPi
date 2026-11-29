package com.alipay.pi.service.accessibility

/** Bounds traversal and output for one accessibility tree snapshot. */
internal class UiTreeBudget(
    private val maxNodes: Int = 1_500,
    private val maxChars: Int = 24_000
) {
    private var visited = 0
    private val output = StringBuilder()
    private var truncated = false

    fun visit(): Boolean {
        if (visited >= maxNodes || output.length >= maxChars) {
            truncated = true
            return false
        }
        visited++
        return true
    }

    fun markTruncated() { truncated = true }

    fun appendLine(line: String): Boolean {
        if (line.length + 1 > maxChars - output.length) {
            truncated = true
            return false
        }
        output.append(line).append('\n')
        return true
    }

    fun result(): String = buildString {
        append(output)
        if (truncated) append("... [UI tree truncated]\n")
    }
}

internal fun uiNodeContent(value: CharSequence?, isPassword: Boolean): String? =
    if (isPassword) null else value?.toString()?.takeIf { it.isNotBlank() }
