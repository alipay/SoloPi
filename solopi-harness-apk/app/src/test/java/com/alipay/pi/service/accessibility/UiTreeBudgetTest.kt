package com.alipay.pi.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeBudgetTest {
    @Test fun nodeBudgetIncludesMoreThanFiveAndMarksTruncation() {
        val budget = UiTreeBudget(maxNodes = 7, maxChars = 1000)
        repeat(7) { assertTrue(budget.visit()); assertTrue(budget.appendLine("item $it")) }
        assertFalse(budget.visit())
        assertTrue(budget.result().contains("item 6\n"))
        assertTrue(budget.result().endsWith("... [UI tree truncated]\n"))
    }

    @Test fun outputBudgetDoesNotWritePartialNodes() {
        val budget = UiTreeBudget(maxNodes = 10, maxChars = 8)
        assertTrue(budget.appendLine("one"))
        assertFalse(budget.appendLine("four"))
        assertEquals("one\n... [UI tree truncated]\n", budget.result())
    }

    @Test fun passwordTextAndDescriptionAreNeverIncluded() {
        assertNull(uiNodeContent("secret", true))
        assertEquals("visible", uiNodeContent("visible", false))
        assertNull(uiNodeContent("   ", false))
    }
}
