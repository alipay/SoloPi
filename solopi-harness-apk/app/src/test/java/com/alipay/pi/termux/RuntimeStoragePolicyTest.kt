package com.alipay.pi.termux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RuntimeStoragePolicyTest {
    @Test
    fun `storage guard accepts exact requirement`() {
        RuntimeStoragePolicy.requireAvailable(256L, 256L, "bootstrap")
    }

    @Test
    fun `storage guard reports required and available space`() {
        val error = assertThrows(IllegalStateException::class.java) {
            RuntimeStoragePolicy.requireAvailable(
                128L * RuntimeStoragePolicy.MIB,
                256L * RuntimeStoragePolicy.MIB,
                "bootstrap"
            )
        }

        assertEquals(
            "Insufficient storage for bootstrap: requires at least 256 MiB free, available 128 MiB",
            error.message
        )
    }

    @Test
    fun `full response overwrites a partial file`() {
        assertEquals(
            DownloadWriteMode.OVERWRITE,
            RuntimeStoragePolicy.downloadWriteMode(200, 1024L, null)
        )
    }

    @Test
    fun `matching partial response appends`() {
        assertEquals(
            DownloadWriteMode.APPEND,
            RuntimeStoragePolicy.downloadWriteMode(206, 1024L, "bytes 1024-2047/4096")
        )
    }

    @Test
    fun `mismatched partial response is rejected`() {
        assertThrows(IllegalStateException::class.java) {
            RuntimeStoragePolicy.downloadWriteMode(206, 1024L, "bytes 0-1023/4096")
        }
    }

    @Test
    fun `malformed partial response is rejected`() {
        assertThrows(IllegalStateException::class.java) {
            RuntimeStoragePolicy.downloadWriteMode(206, 1024L, "bytes 1024-garbage")
        }
    }

    @Test
    fun `partial response with impossible total is rejected`() {
        assertThrows(IllegalStateException::class.java) {
            RuntimeStoragePolicy.downloadWriteMode(206, 1024L, "bytes 1024-2047/2047")
        }
    }

    @Test
    fun `quota warns at eighty percent`() {
        assertEquals(
            StorageQuotaState.WARNING,
            RuntimeStoragePolicy.quotaState(800L, 1000L)
        )
    }

    @Test
    fun `quota blocks new dependencies at ninety percent`() {
        assertEquals(
            StorageQuotaState.BLOCK_NEW_DEPENDENCIES,
            RuntimeStoragePolicy.quotaState(900L, 1000L)
        )
        assertThrows(IllegalStateException::class.java) {
            RuntimeStoragePolicy.requireNewDependencyAllowed(900L, 1000L, "runtime")
        }
    }

    @Test
    fun `quota reports hard limit at one hundred percent`() {
        assertEquals(
            "Storage quota hard limit reached for runtime: used 1 MiB of 1 MiB",
            RuntimeStoragePolicy.hardQuotaError(
                RuntimeStoragePolicy.MIB,
                RuntimeStoragePolicy.MIB,
                "runtime"
            )
        )
    }

    @Test
    fun `projected usage subtracts replaced file before adding new bytes`() {
        assertEquals(950L, RuntimeStoragePolicy.projectedUsage(900L, 50L, 100L))
    }

    @Test
    fun `projected write rejects a write that reaches the hard limit`() {
        assertEquals(
            "Storage quota hard limit reached for evidence: used 1000 MiB of 1000 MiB",
            RuntimeStoragePolicy.projectedHardQuotaError(
                usedBytes = 999L * RuntimeStoragePolicy.MIB,
                replacedBytes = 0L,
                newBytes = RuntimeStoragePolicy.MIB,
                hardQuotaBytes = 1000L * RuntimeStoragePolicy.MIB,
                scope = "evidence"
            )
        )
    }

    @Test
    fun `new run is blocked at ninety percent`() {
        assertThrows(IllegalStateException::class.java) {
            RuntimeStoragePolicy.requireBelowBlockThreshold(900L, 1000L, "test evidence")
        }
    }

    @Test
    fun `hard quota check still allows cleanup execution at ninety percent`() {
        assertNull(RuntimeStoragePolicy.hardQuotaError(900L, 1000L, "Python workspace"))
    }

    @Test
    fun `projected usage saturates instead of overflowing`() {
        assertEquals(
            Long.MAX_VALUE,
            RuntimeStoragePolicy.projectedUsage(Long.MAX_VALUE - 1L, 0L, 2L)
        )
    }
}
