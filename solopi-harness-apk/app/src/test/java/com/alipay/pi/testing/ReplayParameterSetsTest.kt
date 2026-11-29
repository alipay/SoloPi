package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayParameterSetsTest {
    @Test
    fun parsesPrimitiveParameterVariants() {
        val result = ReplayParameterSets.parse(
            """[{"account":"alice","attempt":2,"enabled":true},{"account":"bob"}]"""
        )

        assertTrue(result.error, result.isSuccess)
        assertEquals("2", result.variants[0]["attempt"])
        assertEquals("true", result.variants[0]["enabled"])
        assertEquals("bob", result.variants[1]["account"])
    }

    @Test
    fun rejectsNestedValuesAndInvalidVariableNames() {
        val nested = ReplayParameterSets.parse("""[{"account":{"name":"alice"}}]""")
        val invalidName = ReplayParameterSets.parse("""[{"bad-key":"value"}]""")

        assertFalse(nested.isSuccess)
        assertTrue(nested.error.orEmpty().contains("只能是"))
        assertFalse(invalidName.isSuccess)
        assertTrue(invalidName.error.orEmpty().contains("变量名"))
    }

    @Test
    fun parsesExactVariantsByCaseInRequestedOrder() {
        val result = ReplayParameterSets.parseByCase(
            """{"case-b":[{"mode":"slow"}],"case-a":[{"mode":"fast"},{"mode":"safe"}]}""",
            listOf("case-a", "case-b")
        )

        assertTrue(result.error, result.isSuccess)
        assertEquals(listOf("case-a", "case-b"), result.variantsByCase.keys.toList())
        assertEquals(listOf("fast", "safe"), result.variantsByCase.getValue("case-a").map { it["mode"] })
    }

    @Test
    fun rejectsCaseSnapshotWithMissingOrEmptyCase() {
        val missing = ReplayParameterSets.parseByCase(
            """{"case-a":[{"mode":"fast"}]}""",
            listOf("case-a", "case-b")
        )
        val empty = ReplayParameterSets.parseByCase(
            """{"case-a":[]}""",
            listOf("case-a")
        )

        assertFalse(missing.isSuccess)
        assertTrue(missing.error.orEmpty().contains("不一致"))
        assertFalse(empty.isSuccess)
        assertTrue(empty.error.orEmpty().contains("不能为空"))
    }
}
