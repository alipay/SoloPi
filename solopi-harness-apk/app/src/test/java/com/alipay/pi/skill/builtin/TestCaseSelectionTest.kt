package com.alipay.pi.skill.builtin

import com.alipay.pi.data.db.TestCaseEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TestCaseSelectionTest {
    private val first = TestCaseEntity(
        id = "case-alpha-1111",
        name = "Login happy path",
        intent = "Verify successful login"
    )
    private val second = TestCaseEntity(
        id = "case-beta-2222",
        name = "Login rejected",
        intent = "Verify invalid password"
    )

    @Test
    fun exactIdWinsEvenWhenTextWouldBeAmbiguous() {
        val selected = selectTestCase(
            listOf(first.copy(name = "case-alpha-1111"), first),
            "case-alpha-1111"
        ) as TestCaseSelection.Found

        assertEquals("case-alpha-1111", selected.case.id)
    }

    @Test
    fun uniquePrefixAndUniqueTextResolve() {
        assertEquals(
            second,
            (selectTestCase(listOf(first, second), "case-beta") as TestCaseSelection.Found).case
        )
        assertEquals(
            first,
            (selectTestCase(listOf(first, second), "successful") as TestCaseSelection.Found).case
        )
    }

    @Test
    fun ambiguousAndMissingSelectorsFailClosed() {
        val ambiguous = selectTestCase(listOf(first, second), "Login") as TestCaseSelection.Ambiguous

        assertEquals(listOf(first, second), ambiguous.cases)
        assertSame(TestCaseSelection.Missing, selectTestCase(listOf(first, second), "checkout"))
    }
}
