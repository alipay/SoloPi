package com.alipay.pi.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrNodeFingerprintTest {
    @Test fun changesBeyondTheSummaryBudgetStillChangeTheFingerprint() {
        val prefix = "a".repeat(24_000)
        val summary = UiTreeBudget().apply { appendLine(prefix) }
        assertTrue(summary.result().contains("[UI tree truncated]"))
        val before = OcrNodeFingerprint().apply { record(prefix); record("before") }.finish()
        val after = OcrNodeFingerprint().apply { record(prefix); record("after") }.finish()
        assertNotEquals(before, after)
        assertEquals(before, OcrNodeFingerprint().apply { record(prefix); record("before") }.finish())
    }

    @Test fun fieldBoundariesAndMissingValuesArePartOfTheFingerprint() {
        assertNotEquals(fingerprint("ab", "c"), fingerprint("a", "bc"))
        assertNotEquals(fingerprint(null, "text"), fingerprint("", "text"))
    }

    private fun fingerprint(vararg fields: CharSequence?) = OcrNodeFingerprint().apply { record(*fields) }.finish()
}
