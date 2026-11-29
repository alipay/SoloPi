package com.alipay.pi.termux

import java.io.File
import java.nio.file.Files

internal object RuntimeStoragePolicy {
    private val CONTENT_RANGE_PATTERN = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")

    const val MIB: Long = 1024L * 1024L
    const val BOOTSTRAP_REQUIRED_BYTES: Long = 256L * MIB
    const val PYTHON_REQUIRED_BYTES: Long = 1536L * MIB
    const val NODE_REQUIRED_BYTES: Long = 1024L * MIB
    const val PACKAGE_INSTALL_REQUIRED_BYTES: Long = 256L * MIB
    const val MAX_BOOTSTRAP_DOWNLOAD_BYTES: Long = 64L * MIB
    const val RUNTIME_HARD_QUOTA_BYTES: Long = 1536L * MIB
    const val PYTHON_WORKSPACE_HARD_QUOTA_BYTES: Long = 256L * MIB
    const val NODE_WORKSPACE_HARD_QUOTA_BYTES: Long = 512L * MIB
    const val EVIDENCE_HARD_QUOTA_BYTES: Long = 512L * MIB
    const val QUOTA_WARNING_PERCENT: Int = 80
    const val QUOTA_BLOCK_PERCENT: Int = 90
    const val PREVIOUS_SLOT_OBSERVATION_MS: Long = 24L * 60L * 60L * 1000L

    fun requireAvailable(availableBytes: Long, requiredBytes: Long, operation: String) {
        if (availableBytes >= requiredBytes) return
        throw IllegalStateException(
            "Insufficient storage for $operation: requires at least " +
                "${requiredBytes / MIB} MiB free, available ${availableBytes.coerceAtLeast(0L) / MIB} MiB"
        )
    }

    fun quotaState(usedBytes: Long, hardQuotaBytes: Long): StorageQuotaState {
        require(hardQuotaBytes > 0L) { "Storage quota must be positive" }
        val normalizedUsed = usedBytes.coerceAtLeast(0L)
        return when {
            normalizedUsed >= hardQuotaBytes -> StorageQuotaState.HARD_LIMIT
            normalizedUsed >= percentOf(hardQuotaBytes, QUOTA_BLOCK_PERCENT) ->
                StorageQuotaState.BLOCK_NEW_DEPENDENCIES
            normalizedUsed >= percentOf(hardQuotaBytes, QUOTA_WARNING_PERCENT) ->
                StorageQuotaState.WARNING
            else -> StorageQuotaState.NORMAL
        }
    }

    fun requireNewDependencyAllowed(usedBytes: Long, hardQuotaBytes: Long, scope: String) {
        when (quotaState(usedBytes, hardQuotaBytes)) {
            StorageQuotaState.NORMAL,
            StorageQuotaState.WARNING -> return
            StorageQuotaState.BLOCK_NEW_DEPENDENCIES,
            StorageQuotaState.HARD_LIMIT -> throw IllegalStateException(
                quotaMessage(scope, usedBytes, hardQuotaBytes, "blocks new dependencies")
            )
        }
    }

    fun hardQuotaError(usedBytes: Long, hardQuotaBytes: Long, scope: String): String? {
        return if (quotaState(usedBytes, hardQuotaBytes) == StorageQuotaState.HARD_LIMIT) {
            quotaMessage(scope, usedBytes, hardQuotaBytes, "hard limit reached")
        } else {
            null
        }
    }

    fun requireBelowBlockThreshold(usedBytes: Long, hardQuotaBytes: Long, scope: String) {
        when (quotaState(usedBytes, hardQuotaBytes)) {
            StorageQuotaState.NORMAL,
            StorageQuotaState.WARNING -> return
            StorageQuotaState.BLOCK_NEW_DEPENDENCIES,
            StorageQuotaState.HARD_LIMIT -> throw IllegalStateException(
                quotaMessage(scope, usedBytes, hardQuotaBytes, "blocks new runs")
            )
        }
    }

    fun projectedUsage(usedBytes: Long, replacedBytes: Long, newBytes: Long): Long {
        val base = usedBytes.coerceAtLeast(0L) -
            replacedBytes.coerceIn(0L, usedBytes.coerceAtLeast(0L))
        val normalizedNew = newBytes.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - base < normalizedNew) Long.MAX_VALUE else base + normalizedNew
    }

    fun projectedHardQuotaError(
        usedBytes: Long,
        replacedBytes: Long,
        newBytes: Long,
        hardQuotaBytes: Long,
        scope: String
    ): String? {
        val projected = projectedUsage(usedBytes, replacedBytes, newBytes)
        return if (projected >= hardQuotaBytes) {
            quotaMessage(scope, projected, hardQuotaBytes, "hard limit reached")
        } else {
            null
        }
    }

    fun directorySize(root: File): Long {
        if (!root.exists() || Files.isSymbolicLink(root.toPath())) return 0L
        if (root.isFile) return root.length().coerceAtLeast(0L)
        return root.listFiles().orEmpty().fold(0L) { total, child ->
            val childBytes = directorySize(child)
            if (Long.MAX_VALUE - total < childBytes) Long.MAX_VALUE else total + childBytes
        }
    }

    fun downloadWriteMode(
        responseCode: Int,
        requestedOffset: Long,
        contentRange: String?
    ): DownloadWriteMode = when {
        responseCode == 200 -> DownloadWriteMode.OVERWRITE
        responseCode == 206 && requestedOffset > 0L &&
            contentRange.matchesRequestedOffset(requestedOffset) -> DownloadWriteMode.APPEND
        else -> throw IllegalStateException(
            "Unexpected bootstrap download response: HTTP $responseCode, " +
                "offset=$requestedOffset, contentRange=${contentRange.orEmpty()}"
        )
    }

    private fun String?.matchesRequestedOffset(requestedOffset: Long): Boolean {
        val match = CONTENT_RANGE_PATTERN.matchEntire(orEmpty()) ?: return false
        val start = match.groupValues[1].toLongOrNull() ?: return false
        val end = match.groupValues[2].toLongOrNull() ?: return false
        val total = match.groupValues[3]
        return start == requestedOffset && end >= start &&
            (total == "*" || total.toLongOrNull()?.let { it > end } == true)
    }

    private fun percentOf(bytes: Long, percent: Int): Long = bytes / 100L * percent

    private fun quotaMessage(
        scope: String,
        usedBytes: Long,
        hardQuotaBytes: Long,
        reason: String
    ): String = "Storage quota $reason for $scope: used " +
        "${usedBytes.coerceAtLeast(0L) / MIB} MiB of ${hardQuotaBytes / MIB} MiB"
}

internal enum class DownloadWriteMode {
    APPEND,
    OVERWRITE
}

internal enum class StorageQuotaState {
    NORMAL,
    WARNING,
    BLOCK_NEW_DEPENDENCIES,
    HARD_LIMIT
}
