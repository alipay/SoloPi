package com.alipay.pi.service.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SecondaryDisplayFocusModeTest {
    @Test fun topFocusOptionOnlyChangesFocusIsolationFlag() {
        val isolated = secondaryDisplayFlags(false)
        val interactive = secondaryDisplayFlags(true)
        assertNotEquals(0, isolated and (1 shl 16))
        assertEquals(0, interactive and (1 shl 16))
        assertEquals(isolated and (1 shl 16).inv(), interactive)
        assertNotEquals(0, interactive and (1 shl 14))
        assertNotEquals(0, interactive and (1 shl 10))
    }
}
