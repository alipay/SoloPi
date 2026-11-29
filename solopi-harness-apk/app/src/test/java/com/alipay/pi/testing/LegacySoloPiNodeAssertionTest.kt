package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacySoloPiNodeAssertionTest {
    @Test
    fun matchesAllLegacyAssertionModes() {
        assertTrue(LegacySoloPiNodeAssertion.matches("SoloPi AI", "SoloPi", "assert_contain"))
        assertTrue(LegacySoloPiNodeAssertion.matches("SoloPi", "SoloPi", "assert_accurate"))
        assertTrue(LegacySoloPiNodeAssertion.matches("abc123", "[a-z]+\\d+", "assert_regular"))
        assertTrue(LegacySoloPiNodeAssertion.matches("42", "40", "assert_dayu"))
        assertTrue(LegacySoloPiNodeAssertion.matches("42.0005", "42", "assert_equal"))
        assertFalse(LegacySoloPiNodeAssertion.matches("39", "40", "assert_dayuAndEqual"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { LegacySoloPiNodeAssertion.matches("SoloPi AI", "SoloPi", "unknown") }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { LegacySoloPiNodeAssertion.matches("SoloPi AI", "SoloPi", "${'$'}{mode}") }
    }
}
