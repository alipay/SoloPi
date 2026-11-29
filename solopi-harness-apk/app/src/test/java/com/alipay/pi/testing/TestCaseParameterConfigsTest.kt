package com.alipay.pi.testing

import com.alipay.pi.data.model.TestCaseParameterConfig
import com.alipay.pi.data.model.TestCaseParameterDefinition
import com.alipay.pi.data.model.TestCaseParameterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestCaseParameterConfigsTest {
    @Test
    fun defaultModePublishesDefinitionDefaults() {
        val result = TestCaseParameterConfigs.evaluate(
            TestCaseParameterConfig(
                definitions = listOf(
                    TestCaseParameterDefinition("account", "登录账号", "guest"),
                    TestCaseParameterDefinition("enabled", defaultValue = "true")
                )
            )
        )

        assertTrue(result.error, result.isSuccess)
        assertEquals(listOf(mapOf("account" to "guest", "enabled" to "true")), result.variants)
    }

    @Test
    fun separateModeExpandsCartesianProductInDefinitionOrder() {
        val result = TestCaseParameterConfigs.evaluate(
            TestCaseParameterConfig(
                definitions = listOf(
                    TestCaseParameterDefinition("account", defaultValue = "guest"),
                    TestCaseParameterDefinition("environment", defaultValue = "prod")
                ),
                mode = TestCaseParameterMode.SEPARATE,
                separateValues = mapOf(
                    "account" to listOf("alice", "bob"),
                    "environment" to listOf("prod", "staging")
                )
            )
        )

        assertTrue(result.error, result.isSuccess)
        assertEquals(
            listOf(
                mapOf("account" to "alice", "environment" to "prod"),
                mapOf("account" to "alice", "environment" to "staging"),
                mapOf("account" to "bob", "environment" to "prod"),
                mapOf("account" to "bob", "environment" to "staging")
            ),
            result.variants
        )
    }

    @Test
    fun unionModeMergesMissingFieldsWithDefaults() {
        val result = TestCaseParameterConfigs.evaluate(
            TestCaseParameterConfig(
                definitions = listOf(
                    TestCaseParameterDefinition("account", defaultValue = "guest"),
                    TestCaseParameterDefinition("environment", defaultValue = "prod")
                ),
                mode = TestCaseParameterMode.UNION,
                unionValues = listOf(
                    mapOf("account" to "alice"),
                    mapOf("account" to "bob", "environment" to "staging")
                )
            )
        )

        assertEquals(
            listOf(
                mapOf("account" to "alice", "environment" to "prod"),
                mapOf("account" to "bob", "environment" to "staging")
            ),
            result.variants
        )
    }

    @Test
    fun decoderNormalizesPrimitiveValuesAndRejectsUnknownKeys() {
        val decoded = TestCaseParameterConfigs.decode(
            """
            {
              "definitions":[{"name":"count","defaultValue":"1"}],
              "mode":"union",
              "separateValues":{},
              "unionValues":[{"count":2}]
            }
            """.trimIndent()
        )
        assertEquals("2", decoded.variants.single()["count"])

        val invalid = TestCaseParameterConfigs.decode(
            """{"definitions":[{"name":"known"}],"mode":"union","unionValues":[{"unknown":"x"}]}"""
        )
        assertFalse(invalid.isSuccess)
        assertTrue(invalid.error.orEmpty().contains("没有对应定义"))
    }

    @Test
    fun invalidNamesDuplicatesEmptyUnionAndOversizedProductFailClosed() {
        val invalidName = TestCaseParameterConfigs.evaluate(
            TestCaseParameterConfig(listOf(TestCaseParameterDefinition("bad-key")))
        )
        assertFalse(invalidName.isSuccess)

        val duplicate = TestCaseParameterConfigs.evaluate(
            TestCaseParameterConfig(
                listOf(TestCaseParameterDefinition("same"), TestCaseParameterDefinition("same"))
            )
        )
        assertFalse(duplicate.isSuccess)

        val emptyUnion = TestCaseParameterConfigs.evaluate(
            TestCaseParameterConfig(
                definitions = listOf(TestCaseParameterDefinition("value")),
                mode = TestCaseParameterMode.UNION
            )
        )
        assertFalse(emptyUnion.isSuccess)

        val oversized = TestCaseParameterConfigs.evaluate(
            TestCaseParameterConfig(
                definitions = listOf(
                    TestCaseParameterDefinition("left"),
                    TestCaseParameterDefinition("right")
                ),
                mode = TestCaseParameterMode.SEPARATE,
                separateValues = mapOf(
                    "left" to (1..11).map(Int::toString),
                    "right" to (1..10).map(Int::toString)
                )
            )
        )
        assertFalse(oversized.isSuccess)
        assertTrue(oversized.error.orEmpty().contains("100"))
    }
}
