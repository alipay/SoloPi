package com.alipay.pi.termux

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RuntimeGovernanceInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun activationFailureRestoresPreviousSlotOnDeviceFilesystem() {
        val root = File(context.cacheDir, "runtime-slot-${UUID.randomUUID()}")
        val active = File(root, "usr")
        val staging = File(root, "usr-staging")
        val previous = File(root, "usr-previous")
        try {
            active.mkdirs()
            staging.mkdirs()
            File(active, "version").writeText("current")
            File(staging, "version").writeText("candidate")

            val failure = runCatching {
                RuntimeSlotManager(active, staging, previous).activate {
                    throw IllegalStateException("simulated activation failure")
                }
            }.exceptionOrNull()

            assertTrue(failure is IllegalStateException)
            assertEquals("current", File(active, "version").readText())
            assertFalse(staging.exists())
            assertFalse(previous.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sparseWorkspaceReachesDependencyBlockWithoutConsumingQuotaPhysically() {
        val root = File(context.cacheDir, "runtime-quota-${UUID.randomUUID()}")
        val sparse = File(root, "logical-size.bin")
        try {
            root.mkdirs()
            val blockAt = RuntimeStoragePolicy.NODE_WORKSPACE_HARD_QUOTA_BYTES / 100L *
                RuntimeStoragePolicy.QUOTA_BLOCK_PERCENT
            RandomAccessFile(sparse, "rw").use { it.setLength(blockAt) }

            val measured = RuntimeStoragePolicy.directorySize(root)
            assertEquals(blockAt, measured)
            assertEquals(
                StorageQuotaState.BLOCK_NEW_DEPENDENCIES,
                RuntimeStoragePolicy.quotaState(
                    measured,
                    RuntimeStoragePolicy.NODE_WORKSPACE_HARD_QUOTA_BYTES
                )
            )
            assertTrue(
                runCatching {
                    RuntimeStoragePolicy.requireNewDependencyAllowed(
                        measured,
                        RuntimeStoragePolicy.NODE_WORKSPACE_HARD_QUOTA_BYTES,
                        "instrumentation workspace"
                    )
                }.exceptionOrNull() is IllegalStateException
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
