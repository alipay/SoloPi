package com.alipay.pi.testing

/** Returns a state only for one unambiguous system input-method visibility value. */
internal object ImeVisibilityProbe {
    private val inputShown = Regex("\\bmInputShown=(true|false)\\b")

    fun parse(output: String): Boolean? {
        if (output.length > 256 * 1024) return null
        val values = inputShown.findAll(output).map { it.groupValues[1] == "true" }.toSet()
        return values.singleOrNull()
    }
}
