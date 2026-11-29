package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportJsonDepthTest {
    @Test fun countsOnlyStructuralBracketsAndBoundsNesting() {
        assertTrue(ImportJsonDepth.isAllowed("[".repeat(64) + "0" + "]".repeat(64)))
        assertFalse(ImportJsonDepth.isAllowed("[".repeat(65) + "0" + "]".repeat(65)))
        assertTrue(ImportJsonDepth.isAllowed("""{"text":"[{\\\"}]"}"""))
        assertFalse(ImportJsonDepth.isAllowed("[1"))
        assertFalse(ImportJsonDepth.isAllowed("]"))
    }
}
