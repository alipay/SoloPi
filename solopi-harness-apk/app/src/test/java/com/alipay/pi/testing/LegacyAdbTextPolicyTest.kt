package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyAdbTextPolicyTest {
    @Test fun unicodeIsBoundedAndRequiresValidSurrogates() {
        assertTrue(LegacyAdbTextPolicy.supportsUnicode("中文 🙂 A"))
        assertFalse(LegacyAdbTextPolicy.supportsUnicode("\uD800"))
        assertFalse(LegacyAdbTextPolicy.supportsUnicode("\uDC00"))
        assertFalse(LegacyAdbTextPolicy.supportsUnicode("a\u0000b"))
        assertFalse(LegacyAdbTextPolicy.supportsUnicode("中".repeat(513)))
    }
    @Test fun rejectsUnsupportedAndOversizedTextBeforeMutation() {
        assertTrue(LegacyAdbTextPolicy.supports("A z-1._"))
        assertTrue(LegacyAdbTextPolicy.supports(""))
        assertFalse(LegacyAdbTextPolicy.supports("中文"))
        assertTrue(LegacyAdbTextPolicy.supports("quote' $ & ! @ /"))
        assertTrue(LegacyAdbTextPolicy.supports("%s"))
        assertFalse(LegacyAdbTextPolicy.supports("x".repeat(513)))
    }

    @Test fun segmentsLiteralPercentSWithoutChangingContent() {
        assertEquals(listOf("value%", "s and %", "s"), LegacyAdbTextPolicy.segments("value%s and %s"))
        assertEquals(listOf("%%", "s"), LegacyAdbTextPolicy.segments("%%s"))
        assertEquals(listOf("% value"), LegacyAdbTextPolicy.segments("% value"))
        assertTrue(LegacyAdbTextPolicy.segments("").isEmpty())
    }
}
