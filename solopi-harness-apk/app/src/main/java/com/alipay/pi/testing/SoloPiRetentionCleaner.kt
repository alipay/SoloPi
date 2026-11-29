package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.cli.HarnessArtifactStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class RetentionCleanupResult(val removedFiles: Int, val retainedFiles: Int)

object RetentionFileCleaner {
    fun clean(roots: List<File>, cutoffMs: Long): RetentionCleanupResult {
        var removed = 0
        roots.filter(File::isDirectory).forEach { root ->
            root.walkBottomUp().forEach { file ->
                when {
                    file == root -> Unit
                    file.isFile && file.lastModified() <= cutoffMs -> if (file.delete()) removed++
                    file.isDirectory && file.list().isNullOrEmpty() -> file.delete()
                }
            }
        }
        val retained = roots.filter(File::isDirectory).sumOf { root ->
            root.walkTopDown().count(File::isFile)
        }
        return RetentionCleanupResult(removed, retained)
    }
}

@Singleton
class SoloPiRetentionCleaner @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val artifactStore: HarnessArtifactStore
) {
    fun clean(retentionDays: Int, nowMs: Long = System.currentTimeMillis()): RetentionCleanupResult {
        if (retentionDays < 0) return RetentionCleanupResult(0, retainedFileCount())
        val effectiveDays = retentionDays.coerceAtLeast(1)
        val retentionMs = effectiveDays * DAY_MS
        val cutoff = nowMs - retentionMs
        val fileResult = RetentionFileCleaner.clean(managedRoots(), cutoff)
        val artifactResult = artifactStore.cleanup(emptyList(), emptyList(), retentionMs)
        return RetentionCleanupResult(
            removedFiles = fileResult.removedFiles + artifactResult.removedFiles,
            retainedFiles = fileResult.retainedFiles + artifactResult.retainedFiles
        )
    }

    private fun retainedFileCount(): Int = managedRoots().filter(File::isDirectory).sumOf { root ->
        root.walkTopDown().count(File::isFile)
    }

    private fun managedRoots(): List<File> = listOf(
        File(context.filesDir, "test_screenshots"),
        File(context.filesDir, "test_logcat")
    )

    private companion object {
        const val DAY_MS = 24L * 60L * 60L * 1_000L
    }
}
