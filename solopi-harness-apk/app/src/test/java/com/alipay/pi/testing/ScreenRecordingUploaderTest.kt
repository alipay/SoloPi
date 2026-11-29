package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ScreenRecordingUploaderTest {
    @Test
    fun acceptsHttpsAndLoopbackHttp() {
        assertEquals("https", ScreenRecordingUploader.validateUploadUrl("https://example.com/results").scheme)
        assertEquals("http", ScreenRecordingUploader.validateUploadUrl("http://127.0.0.1:8080/results").scheme)
        assertEquals("http", ScreenRecordingUploader.validateUploadUrl("http://localhost/results").scheme)
    }

    @Test
    fun rejectsRemoteHttpAndEmbeddedCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            ScreenRecordingUploader.validateUploadUrl("http://example.com/results")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScreenRecordingUploader.validateUploadUrl("https://user:secret@example.com/results")
        }
    }
}
