package com.alipay.pi.service.accessibility

import javax.inject.Inject
import javax.inject.Singleton

data class ToastObservation(
    val text: String,
    val packageName: String?,
    val timestampMs: Long
)

enum class ToastMatchMode(val wireName: String) {
    EXACT("exact"),
    CONTAINS("contains"),
    REGEX("regex"),
    GREATER_THAN("greater_than"),
    GREATER_OR_EQUAL("greater_or_equal"),
    NUMERIC_EQUAL("numeric_equal"),
    LESS_THAN("less_than"),
    LESS_OR_EQUAL("less_or_equal");

    companion object {
        fun fromWireName(value: String): ToastMatchMode? = entries.firstOrNull { it.wireName == value }
        fun fromLegacyName(value: String): ToastMatchMode? = when (value) {
            "assert_contain" -> CONTAINS
            "assert_accurate" -> EXACT
            "assert_regular" -> REGEX
            "assert_dayu" -> GREATER_THAN
            "assert_dayuAndEqual" -> GREATER_OR_EQUAL
            "assert_equal" -> NUMERIC_EQUAL
            "assert_xiaoyu" -> LESS_THAN
            "assert_xiaoyuAndEqual" -> LESS_OR_EQUAL
            else -> null
        }
    }
}

@Singleton
class ToastEventTracker internal constructor(
    private val nowMs: () -> Long
) {
    @Inject
    constructor() : this(System::currentTimeMillis)

    private val lock = Any()
    private val observations = ArrayDeque<ToastObservation>()

    fun record(text: String, packageName: String?): ToastObservation? {
        val normalized = text.trim()
        if (normalized.isEmpty()) return null
        val observation = ToastObservation(normalized, packageName?.takeIf(String::isNotBlank), nowMs())
        synchronized(lock) {
            pruneLocked(observation.timestampMs)
            observations.addLast(observation)
            while (observations.size > MAX_OBSERVATIONS) observations.removeFirst()
        }
        return observation
    }

    fun latestMatching(
        expected: String,
        mode: ToastMatchMode,
        packageName: String?,
        sinceMs: Long
    ): ToastObservation? = synchronized(lock) {
        pruneLocked(nowMs())
        observations.lastOrNull { observation ->
            observation.timestampMs >= sinceMs &&
                (packageName.isNullOrBlank() || observation.packageName == packageName) &&
                matches(observation.text, expected, mode)
        }
    }

    fun clear() = synchronized(lock) { observations.clear() }

    private fun pruneLocked(currentMs: Long) {
        val cutoff = currentMs - RETENTION_MS
        while (observations.firstOrNull()?.timestampMs?.let { it < cutoff } == true) {
            observations.removeFirst()
        }
    }

    companion object {
        private const val MAX_OBSERVATIONS = 32
        private const val RETENTION_MS = 30_000L

        internal fun matches(actual: String, expected: String, mode: ToastMatchMode): Boolean = when (mode) {
            ToastMatchMode.EXACT -> actual == expected
            ToastMatchMode.CONTAINS -> actual.contains(expected)
            ToastMatchMode.REGEX -> Regex(expected).matches(actual)
            ToastMatchMode.GREATER_THAN -> compareNumbers(actual, expected) { actualValue, expectedValue ->
                actualValue > expectedValue
            }
            ToastMatchMode.GREATER_OR_EQUAL -> compareNumbers(actual, expected) { actualValue, expectedValue ->
                actualValue >= expectedValue
            }
            ToastMatchMode.NUMERIC_EQUAL -> compareNumbers(actual, expected) { actualValue, expectedValue ->
                kotlin.math.abs(actualValue - expectedValue) <= 0.001
            }
            ToastMatchMode.LESS_THAN -> compareNumbers(actual, expected) { actualValue, expectedValue ->
                actualValue < expectedValue
            }
            ToastMatchMode.LESS_OR_EQUAL -> compareNumbers(actual, expected) { actualValue, expectedValue ->
                actualValue <= expectedValue
            }
        }

        private inline fun compareNumbers(
            actual: String,
            expected: String,
            predicate: (Double, Double) -> Boolean
        ): Boolean {
            val actualValue = actual.toDoubleOrNull() ?: return false
            val expectedValue = expected.toDoubleOrNull() ?: return false
            return predicate(actualValue, expectedValue)
        }
    }
}
