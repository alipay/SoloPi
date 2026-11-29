package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep

/** Bounded interpreter for SoloPi-compatible variables and flattened control-flow steps. */
object ReplayControlFlow {
    const val SET_VARIABLE = "solopi_set_variable"
    const val SET_NODE_VARIABLE = "solopi_set_node_variable"
    const val LOAD_VARIABLES = "solopi_load_variables"
    const val CHECK = "solopi_check"
    const val ASSERT_NODE = "solopi_assert_node"
    const val CHANGE_MODE = "solopi_change_mode"
    const val FINISH = "solopi_finish"
    const val IF = "solopi_if"
    const val WHILE = "solopi_while"
    const val BREAK = "solopi_break"
    const val CONTINUE = "solopi_continue"

    private const val DEFAULT_MAX_LOOP_ITERATIONS = 100
    private const val ABSOLUTE_MAX_LOOP_ITERATIONS = 1_000
    private const val MAX_EXPANDED_STEPS = 10_000
    // Android ICU rejects an unescaped closing brace even though the desktop JDK accepts it.
    private val variablePattern = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?:\\.([A-Za-z_][A-Za-z0-9_]*))?\\}")

    data class Expansion(val steps: List<TestStep>, val variables: Map<String, String>)

    fun expand(steps: List<TestStep>, initialVariables: Map<String, String> = emptyMap()): Expansion {
        val interpreter = Interpreter(steps, initialVariables.toMutableMap())
        val signal = interpreter.expandRange(0, steps.size, inLoop = false)
        require(signal == Signal.NONE) { "break/continue used outside a while block" }
        return Expansion(interpreter.output.toList(), interpreter.variables.toMap())
    }

    internal fun substitute(
        value: String,
        variables: Map<String, String>,
        nodeFields: Map<String, String> = emptyMap()
    ): String =
        variablePattern.replace(value) { match ->
            val name = match.groupValues[1]
            val field = match.groupValues[2]
            if (name == "node" && field.isNotEmpty()) {
                return@replace nodeFields[field] ?: match.value
            }
            val raw = variables[name] ?: return@replace match.value
            when (field) {
                "" -> raw
                "length" -> raw.length.toString()
                else -> match.value
            }
        }

    internal fun evaluateCondition(
        expression: String,
        variables: Map<String, String>,
        nodeFields: Map<String, String> = emptyMap()
    ): Boolean {
        val resolved = substitute(expression, variables, nodeFields).trim()
        val operators = listOf(">=", "<=", "==", "<>", "!=", ">", "<", "=")
        val operator = operators.firstOrNull { resolved.contains(it) }
            ?: throw IllegalArgumentException("Unsupported condition: $expression")
        val parts = resolved.split(operator, limit = 2)
        require(parts.size == 2) { "Invalid condition: $expression" }
        val left = parts[0].trim()
        val right = parts[1].trim()
        return when (operator) {
            ">=" -> evaluateInteger(left) >= evaluateInteger(right)
            "<=" -> evaluateInteger(left) <= evaluateInteger(right)
            ">" -> evaluateInteger(left) > evaluateInteger(right)
            "<" -> evaluateInteger(left) < evaluateInteger(right)
            "==" -> evaluateInteger(left) == evaluateInteger(right)
            "<>" -> evaluateInteger(left) != evaluateInteger(right)
            "!=" -> evaluateString(left) != evaluateString(right)
            "=" -> evaluateString(left) == evaluateString(right)
            else -> false
        }
    }

    internal fun evaluateInteger(expression: String): Int {
        return expression.split('+').fold(0) { total, term ->
            val product = term.split('*').fold(1) { product, factor ->
                product * factor.trim().toInt()
            }
            total + product
        }
    }

    internal fun evaluateString(expression: String): String =
        expression.split('+').joinToString(separator = "") { it.trim() }

    internal fun fixedLoopCount(expression: String, variables: Map<String, String>): Int? {
        val resolved = substitute(expression, variables)
        if (!resolved.startsWith("loop::")) return null
        val count = resolved.removePrefix("loop::").trim().toInt()
        require(count >= 0) { "loop count must be non-negative" }
        return count
    }

    internal fun resolvedScope(step: TestStep, index: Int, endExclusive: Int, source: List<TestStep>, variables: Map<String, String>): Int {
        fun integer(value: Any?): Int? = runCatching {
            when (value) {
                is Number -> value.toString().toBigDecimal().intValueExact()
                is String -> value.toIntOrNull()
                else -> null
            }
        }.getOrNull()
        require(index in source.indices && endExclusive in (index + 1)..source.size) { "Invalid control block" }
        val rawExpression = step.arguments["legacy_scope_expr"]
        require(rawExpression == null || rawExpression is String) { "Invalid legacy scope expression" }
        val expression = rawExpression as? String
        if (expression == null) {
            val scope = integer(step.arguments["scope"]) ?: throw IllegalArgumentException("${step.toolName} requires integer scope")
            require(scope >= 0 && scope <= endExclusive - index - 1) { "Control scope exceeds its containing block" }
            return scope
        }
        val count = substitute(expression, variables).toIntOrNull()
            ?: throw IllegalArgumentException("Legacy scope requires integer value")
        require(count >= 0 && count <= endExclusive - index - 1) { "Legacy scope exceeds its containing block" }
        val group = integer(step.arguments["legacy_group_index"])
            ?: throw IllegalArgumentException("Missing legacy group")
        require(group >= 0 && group < source.size && integer(step.arguments["legacy_group_part"]) == 0 &&
            integer(step.arguments["legacy_group_size"]) == 1) { "Invalid legacy control group" }
        var position = index + 1
        repeat(count) { groupOffset ->
            require(position < endExclusive) { "Missing legacy group" }
            val first = source[position].arguments
            val size = integer(first["legacy_group_size"]) ?: throw IllegalArgumentException("Missing legacy group size")
            require(size > 0 && size <= endExclusive - position) { "Invalid legacy group size" }
            repeat(size) { part ->
                val fields = source[position + part].arguments
                require(integer(fields["legacy_group_index"]) == group + groupOffset + 1 &&
                    integer(fields["legacy_group_part"]) == part && integer(fields["legacy_group_size"]) == size) {
                    "Legacy step group was changed"
                }
            }
            position += size
        }
        return position - index - 1
    }

    internal fun resolveStep(step: TestStep, variables: Map<String, String>): TestStep {
        var arguments = step.arguments.mapValues { (_, value) -> substituteValue(value, variables) }
        if (arguments.containsKey("legacy_local_position")) {
            val raw = arguments["legacy_local_position"] as? String
                ?: throw IllegalArgumentException("Invalid legacy local position")
            val values = raw.split(',').map { it.trim().toDoubleOrNull() }
            require(values.size == 2 && values.all { it != null && it.isFinite() && it in 0.0..1.0 }) {
                "Invalid legacy local position"
            }
            arguments = arguments - "legacy_local_position" + mapOf("fraction_x" to values[0]!!, "fraction_y" to values[1]!!)
        }
        if (arguments.containsKey("legacy_node_scroll_position")) {
            val raw = arguments["legacy_node_scroll_position"] as? String
                ?: throw IllegalArgumentException("Invalid legacy scroll position")
            val values = raw.split(',').map { it.trim().toDoubleOrNull() }
            require(values.size == 2 && values.all { it != null && it.isFinite() && it in 0.0..1.0 }) {
                "Invalid legacy scroll position"
            }
            arguments = arguments - "legacy_node_scroll_position" +
                mapOf("node_fraction_x" to values[0]!!, "node_fraction_y" to values[1]!!)
        }
        if (arguments.containsKey("legacy_absolute_position") || arguments.containsKey("legacy_bounded_position")) {
            val absolute = arguments.containsKey("legacy_absolute_position")
            require(absolute != arguments.containsKey("legacy_bounded_position")) { "Conflicting legacy positions" }
            val key = if (absolute) "legacy_absolute_position" else "legacy_bounded_position"
            val raw = arguments[key] as? String ?: throw IllegalArgumentException("Invalid legacy position")
            val values = raw.split(',').map { it.trim().toDoubleOrNull() }
            require(values.size == 2 && values.all { it != null && it.isFinite() }) { "Invalid legacy position" }
            val x: Int
            val y: Int
            if (absolute) {
                require(values.all { it!! > 1.0 && it <= Int.MAX_VALUE }) { "Invalid legacy absolute position" }
                x = values[0]!!.toInt(); y = values[1]!!.toInt()
            } else {
                require(values.all { it!! in 0.0..1.0 }) { "Invalid legacy relative position" }
                val bounds = (arguments["legacy_coordinate_bounds"] as? String)?.split(',')?.map { it.toIntOrNull() }
                require(bounds?.size == 4 && bounds.all { it != null }) { "Invalid legacy coordinate bounds" }
                val (left, top, right, bottom) = bounds!!.map { it!! }
                require(left >= 0 && top >= 0 && right > left && bottom > top) { "Invalid legacy coordinate bounds" }
                x = (left + (right.toLong() - left) * values[0]!!).toInt()
                y = (top + (bottom.toLong() - top) * values[1]!!).toInt()
            }
            arguments = arguments - key - "legacy_coordinate_bounds" + mapOf("x" to x, "y" to y)
        }
        return step.copy(
            arguments = arguments,
            expected = step.expected?.let { substitute(it, variables) },
            assertion = step.assertion?.copy(
                params = step.assertion.params.mapValues { (_, value) -> substituteValue(value, variables) }
            )
        )
    }

    internal fun assignmentName(step: TestStep, variables: Map<String, String>): String =
        substitute(step.arguments["name"]?.toString()?.takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("${step.toolName} requires name"), variables)

    internal fun assignmentType(step: TestStep, variables: Map<String, String>): String {
        val legacy = step.arguments["legacy_alloc_type"]?.toString() ?: return step.arguments["type"]?.toString() ?: "string"
        return when (substitute(legacy, variables)) {
            "0" -> "integer"
            "1" -> "string"
            else -> throw IllegalArgumentException("Unsupported legacy variable type")
        }
    }

    private fun substituteValue(value: Any?, variables: Map<String, String>): Any? = when (value) {
        is String -> substitute(value, variables)
        is Map<*, *> -> value.entries.associate { it.key.toString() to substituteValue(it.value, variables) }
        is List<*> -> value.map { substituteValue(it, variables) }
        else -> value
    }

    private enum class Signal { NONE, BREAK, CONTINUE }

    private class Interpreter(
        private val source: List<TestStep>,
        val variables: MutableMap<String, String>
    ) {
        val output = mutableListOf<TestStep>()

        fun expandRange(start: Int, endExclusive: Int, inLoop: Boolean): Signal {
            var index = start
            while (index < endExclusive) {
                val step = source[index]
                when (step.toolName) {
                    SET_VARIABLE -> applyVariable(step)
                    IF -> {
                        val scope = scopeOf(step, index, endExclusive)
                        if (evaluateCondition(requiredString(step, "expression"), variables)) {
                            val signal = expandRange(index + 1, index + 1 + scope, inLoop)
                            if (signal != Signal.NONE) return signal
                        }
                        index += scope
                    }
                    WHILE -> {
                        val scope = scopeOf(step, index, endExclusive)
                        val expression = requiredString(step, "expression")
                        val fixedCount = fixedLoopCount(expression, variables)
                        fun condition(iteration: Int): Boolean = fixedCount?.let { iteration < it } ?: loopCondition(expression, iteration)
                        val requestedLimit = number(step.arguments["max_iterations"])?.toInt()
                            ?: DEFAULT_MAX_LOOP_ITERATIONS
                        val maxIterations = requestedLimit.coerceIn(1, ABSOLUTE_MAX_LOOP_ITERATIONS)
                        var iteration = 0
                        while (condition(iteration) && iteration < maxIterations) {
                            iteration++
                            when (expandRange(index + 1, index + 1 + scope, inLoop = true)) {
                                Signal.BREAK -> break
                                Signal.CONTINUE, Signal.NONE -> Unit
                            }
                        }
                        if (iteration >= maxIterations && condition(iteration)) {
                            throw IllegalArgumentException("while exceeded max_iterations=$maxIterations")
                        }
                        index += scope
                    }
                    BREAK -> if (inLoop) return Signal.BREAK else return Signal.BREAK
                    CONTINUE -> if (inLoop) return Signal.CONTINUE else return Signal.CONTINUE
                    else -> appendResolved(step)
                }
                index++
            }
            return Signal.NONE
        }

        private fun loopCondition(expression: String, completedIterations: Int): Boolean {
            if (expression.startsWith("loop::")) {
                val count = expression.removePrefix("loop::").trim().toInt()
                require(count >= 0) { "loop count must be non-negative" }
                return completedIterations < count
            }
            return evaluateCondition(expression, variables)
        }

        private fun applyVariable(step: TestStep) {
            val name = assignmentName(step, variables)
            require(Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(name)) { "Invalid variable name: $name" }
            val raw = substitute(requiredString(step, "value"), variables)
            val type = assignmentType(step, variables)
            variables[name] = when (type) {
                "integer" -> evaluateInteger(raw).toString()
                "string" -> evaluateString(raw)
                else -> throw IllegalArgumentException("Unsupported variable type: $type")
            }
        }

        private fun appendResolved(step: TestStep) {
            require(output.size < MAX_EXPANDED_STEPS) { "Expanded replay exceeds $MAX_EXPANDED_STEPS steps" }
            val resolved = resolveStep(step, variables)
            output += resolved.copy(arguments = resolved.arguments - "legacy_group_index" - "legacy_group_part" - "legacy_group_size")
        }

        private fun scopeOf(step: TestStep, index: Int, endExclusive: Int): Int {
            return resolvedScope(step, index, endExclusive, source, variables)
        }

        private fun requiredString(step: TestStep, key: String): String =
            step.arguments[key]?.toString()?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("${step.toolName} requires $key")

        private fun number(value: Any?): Number? = when (value) {
            is Number -> value
            is String -> value.toLongOrNull()
            else -> null
        }
    }
}
