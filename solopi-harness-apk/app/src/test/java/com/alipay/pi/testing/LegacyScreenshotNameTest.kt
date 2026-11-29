package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyScreenshotNameTest {
    @Test fun preservesNamesAndAddsPngSuffix() {
        assertEquals("登录页面.png", LegacyScreenshotName.fileName("登录页面"))
        assertEquals("capture.png.png", LegacyScreenshotName.fileName("capture.png"))
        assertEquals(255, LegacyScreenshotName.fileName("a".repeat(251)).toByteArray(Charsets.UTF_8).size)
    }

    @Test fun rejectsUnsafeOrUnresolvedNames() {
        for (name in listOf("", " ", ".", "..", "../capture", "a/b", "a\\b", "a${'\u0000'}b", "\${missing}", "a".repeat(252))) {
            assertThrows(name, IllegalArgumentException::class.java) { LegacyScreenshotName.fileName(name) }
        }
    }
}
