package com.alipay.pi.ui.test

import org.junit.Assert.assertEquals
import org.junit.Test

class ArgumentTextLimitTest {
    @Test fun preservesOversizedStoredContentWithoutTruncatingOnEdit() {
        val current = "x".repeat(150_000)
        assertEquals(current, ArgumentTextLimit.update(current, current + "y", 100_000))
        val replacement = "y" + current.drop(1)
        assertEquals(replacement, ArgumentTextLimit.update(current, replacement, 100_000))
        val shortened = current.drop(1)
        assertEquals(shortened, ArgumentTextLimit.update(current, shortened, 100_000))
        assertEquals("short", ArgumentTextLimit.update("short", "x".repeat(100_001), 100_000))
    }
}
