package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotVerdictParserTest {

    @Test
    fun nonJsonIsUnknownAndBlocked() {
        val verdict = ScreenshotVerdictParser.parse("看起来大概没问题")
        assertEquals(ScreenshotJudge.VerdictStatus.UNKNOWN, verdict.status)
        assertFalse(verdict.passed)
        assertFalse(verdict.conclusive)
    }

    @Test
    fun parsesNewAndLegacyFormats() {
        val pass = ScreenshotVerdictParser.parse("```json\n{\"status\":\"PASS\",\"reason\":\"可见\"}\n```")
        val fail = ScreenshotVerdictParser.parse("{\"passed\":false,\"reason\":\"缺失\"}")
        assertTrue(pass.passed)
        assertEquals(ScreenshotJudge.VerdictStatus.FAIL, fail.status)
    }
}
