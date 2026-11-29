package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep

/** Builds a replay-time node read without saving the currently observed value. */
internal object RecordingNodeVariableStepFactory {
    private val namePattern = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")
    private val fields = setOf("text", "description", "resourceId")

    fun create(selection: RecordingNodeSelectionPolicy.Selection, name: String, field: String): TestStep? {
        if (!namePattern.matches(name) || field !in fields || selection.node.sensitive || selection.locator.isEmpty()) return null
        val value = when (field) {
            "text" -> selection.node.text
            "description" -> selection.node.description
            else -> selection.node.resourceId
        } ?: return null
        if (value.length > 4_000) return null
        return TestStep(toolName = ReplayControlFlow.SET_NODE_VARIABLE, arguments = mapOf(
            "name" to name, "type" to "string", "value" to "\${node.$field}", "node_field" to field,
            "locator" to (selection.locator + mapOf("require_non_sensitive" to true))))
    }
}
