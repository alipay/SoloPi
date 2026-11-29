package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PerformanceSessionUploaderTest {
    @Test
    fun `accepts https and loopback http`() {
        assertEquals(
            "https",
            PerformanceSessionUploader.validateUploadUrl("https://example.com/performance").scheme
        )
        assertEquals(
            "127.0.0.1",
            PerformanceSessionUploader.validateUploadUrl("http://127.0.0.1:8080/upload").host
        )
    }

    @Test
    fun `rejects external cleartext and user info`() {
        assertThrows(IllegalArgumentException::class.java) {
            PerformanceSessionUploader.validateUploadUrl("http://example.com/upload")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PerformanceSessionUploader.validateUploadUrl("https://user:secret@example.com/upload")
        }
    }
}
