package com.alipay.pi.testing

import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PerformanceResourceCleanupTest {
    @Test fun failureMessagesPreserveOriginalCause() {
        assertEquals("cleanup failed", performanceFailureMessage(null, "cleanup failed"))
        assertEquals("sampling failed; cleanup failed", performanceFailureMessage("sampling failed", "cleanup failed"))
    }
    @Test fun closesEveryResourceAndReportsFailures() {
        val calls = mutableListOf<Int>()
        val failure = closePerformanceResources(listOf(
            Closeable { calls.add(1); throw IllegalStateException("first") },
            Closeable { calls.add(2) },
            Closeable { calls.add(3); throw IllegalArgumentException("second") }
        ))
        assertEquals(listOf(1, 2, 3), calls)
        assertEquals("first", failure?.message)
        assertEquals("second", failure?.suppressed?.single()?.message)
        assertNull(closePerformanceResources(listOf(Closeable {})))
    }
}
