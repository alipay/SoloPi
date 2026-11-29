package com.alipay.pi.testing

import java.security.MessageDigest

/** Names and IDs used by the original SoloPi history resolver. */
internal object LegacyHistoryFormat {
    private val folders = listOf(
        Regex("performance-[A-Za-z0-9][A-Za-z0-9._-]{0,115}"),
        Regex("\\d{14}_\\d{14}"),
        Regex("\\d{2}月\\d{2}日\\d{2}:\\d{2}:\\d{2}-\\d{2}月\\d{2}日\\d{2}:\\d{2}:\\d{2}"),
        Regex("\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}_\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")
    )
    private val strictCsv = Regex("(.+?)_(.+?)_([0-9a-fA-F]{16})_(\\d+)_(\\d+)\\.csv")
    private val legacyCsv = Regex("(.+?)_(.+?)_(\\d+)_(\\d+)\\.csv")

    data class PerformanceFile(val name: String, val source: String, val startTime: Long, val endTime: Long)

    fun isSafeSegment(value: String): Boolean = value.isNotEmpty() && value != "." && value != ".." &&
        value.none { it == '/' || it == '\\' || Character.isISOControl(it) }

    fun isPerformanceFolder(name: String): Boolean = isSafeSegment(name) && folders.any { it.matches(name) }

    fun performanceFile(name: String): PerformanceFile? {
        if (!isSafeSegment(name)) return null
        val strict = strictCsv.matchEntire(name)
        val match = strict ?: legacyCsv.matchEntire(name) ?: return null
        val start = match.groupValues[if (strict != null) 4 else 3].toLongOrNull() ?: return null
        val end = match.groupValues[if (strict != null) 5 else 4].toLongOrNull() ?: return null
        return PerformanceFile(match.groupValues[1], match.groupValues[2], start, end)
    }

    fun id(kind: String, folder: String): String {
        require(kind == "replay" || kind == "performance")
        require(isSafeSegment(folder))
        val hash = MessageDigest.getInstance("SHA-256").digest("$kind\u0000$folder".toByteArray(Charsets.UTF_8))
        return kind + "-" + hash.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
