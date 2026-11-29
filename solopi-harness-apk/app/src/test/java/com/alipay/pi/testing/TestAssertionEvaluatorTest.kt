package com.alipay.pi.testing

import com.alipay.pi.data.model.TestAssertion
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestAssertionEvaluatorTest {

    @Test
    fun textContainsNormalizesCaseWidthWhitespaceAndPunctuation() {
        val tree = """[TextView] text="ＳｏｌｏＰＩ - theta"""
        val verdict = TestAssertionEvaluator.evaluate(
            TestAssertion("text_contains", mapOf("text" to "Solo Pi")),
            tree,
            priorToolErrored = false,
            priorToolContent = ""
        )
        assertTrue(verdict.passed)
    }

    @Test
    fun unsupportedAssertionFailsClosed() {
        val verdict = TestAssertionEvaluator.evaluate(
            TestAssertion("future_assertion"),
            "screen",
            priorToolErrored = false,
            priorToolContent = ""
        )
        assertFalse(verdict.passed)
    }
}
