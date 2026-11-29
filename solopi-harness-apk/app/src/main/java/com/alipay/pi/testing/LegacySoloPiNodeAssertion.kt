package com.alipay.pi.testing

object LegacySoloPiNodeAssertion {
    fun matches(observed: String, expected: String, mode: String?): Boolean = when (mode) {
        "assert_accurate" -> observed == expected
        "assert_regular" -> Regex(expected).matches(observed)
        "assert_dayu" -> observed.toDouble() > expected.toDouble()
        "assert_dayuAndEqual" -> observed.toDouble() >= expected.toDouble()
        "assert_equal" -> kotlin.math.abs(observed.toDouble() - expected.toDouble()) <= 0.001
        "assert_xiaoyu" -> observed.toDouble() < expected.toDouble()
        "assert_xiaoyuAndEqual" -> observed.toDouble() <= expected.toDouble()
        null, "assert_contain" -> observed.contains(expected)
        else -> throw IllegalArgumentException("Unsupported legacy assertion mode")
    }
}
