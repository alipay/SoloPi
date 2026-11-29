package com.alipay.pi.termux

import java.io.File
import java.io.IOException
import java.nio.file.Files

internal class RuntimeSlotManager(
    private val activeDir: File,
    private val stagingDir: File,
    private val previousDir: File
) {
    fun activate(configureAndValidate: (File) -> Unit) {
        require(stagingDir.isDirectory) { "Runtime staging slot is missing: $stagingDir" }
        deleteSlot(previousDir, "previous")

        val hadActive = activeDir.exists()
        if (hadActive && !activeDir.renameTo(previousDir)) {
            throw IOException("Unable to move active runtime to previous slot")
        }

        if (!stagingDir.renameTo(activeDir)) {
            if (hadActive && !previousDir.renameTo(activeDir)) {
                throw IOException("Unable to activate staging runtime or restore previous slot")
            }
            throw IOException("Unable to activate runtime staging slot")
        }

        try {
            configureAndValidate(activeDir)
        } catch (activationFailure: Throwable) {
            deleteSlot(activeDir, "failed active")
            if (hadActive && !previousDir.renameTo(activeDir)) {
                activationFailure.addSuppressed(
                    IOException("Unable to restore previous runtime after activation failure")
                )
            }
            throw activationFailure
        }
    }

    fun recoverPreviousIfActiveInvalid(isHealthy: (File) -> Boolean): Boolean {
        if (isHealthy(activeDir) || !isHealthy(previousDir)) return false
        deleteSlot(activeDir, "invalid active")
        if (!previousDir.renameTo(activeDir)) {
            throw IOException("Unable to restore previous runtime slot")
        }
        return true
    }

    fun prunePrevious() {
        deleteSlot(previousDir, "previous")
    }

    fun clearStaging() {
        deleteSlot(stagingDir, "staging")
    }

    private fun deleteSlot(slot: File, label: String) {
        if (!slot.exists() && !Files.isSymbolicLink(slot.toPath())) return
        try {
            deleteWithoutFollowingLinks(slot)
        } catch (error: IOException) {
            throw IOException("Unable to delete $label runtime slot: $slot", error)
        }
    }

    private fun deleteWithoutFollowingLinks(file: File) {
        val path = file.toPath()
        if (!Files.isSymbolicLink(path) && file.isDirectory) {
            file.listFiles().orEmpty().forEach(::deleteWithoutFollowingLinks)
        }
        Files.deleteIfExists(path)
    }
}
