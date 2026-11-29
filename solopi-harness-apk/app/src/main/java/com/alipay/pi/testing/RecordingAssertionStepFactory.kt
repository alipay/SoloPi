package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep

/** Converts an explicitly selected node and assertion configuration to a replay step. */
internal object RecordingAssertionStepFactory {
    private val fields = setOf("text", "description", "resourceId")
    private val modes = setOf("assert_accurate", "assert_contain", "assert_regular", "assert_dayu",
        "assert_dayuAndEqual", "assert_equal", "assert_xiaoyu", "assert_xiaoyuAndEqual")

    fun create(selection: RecordingNodeSelectionPolicy.Selection, field: String, mode: String, expected: String): TestStep? {
        if (selection.node.sensitive || field !in fields || mode !in modes || expected.isBlank() || expected.length > 4000) return null
        if (!expected.contains("\${")) {
            if (mode == "assert_regular" && runCatching { Regex(expected) }.isFailure) return null
            if (mode in setOf("assert_dayu", "assert_dayuAndEqual", "assert_equal", "assert_xiaoyu", "assert_xiaoyuAndEqual") &&
                expected.toDoubleOrNull()?.isFinite() != true) return null
        }
        val value = when (field) {
            "text" -> selection.node.text
            "description" -> selection.node.description
            "resourceId" -> selection.node.resourceId
            else -> null
        }
        if (value == null || selection.locator.isEmpty()) return null
        return TestStep(toolName = ReplayControlFlow.ASSERT_NODE,
            arguments = mapOf("locator" to (selection.locator + ("require_non_sensitive" to true)),
                "recorded_node_assertion" to true, "field" to field, "mode" to mode, "expected" to expected))
    }
}
