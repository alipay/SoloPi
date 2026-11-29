package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep

/** Preserve the existing SoloPi expression semantics for replay-time assignments. */
internal object RecordingVariableStepFactory {
    private val namePattern = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")

    fun create(name: String, type: String, expression: String): TestStep? {
        if (!namePattern.matches(name) || type !in setOf("string", "integer") ||
            expression.isBlank() || expression.length > 4_000) return null
        if (type == "integer" && !expression.contains("\${") &&
            runCatching { ReplayControlFlow.evaluateInteger(expression) }.isFailure) return null
        return TestStep(toolName = ReplayControlFlow.SET_VARIABLE,
            arguments = mapOf("name" to name, "type" to type, "value" to expression))
    }
}
