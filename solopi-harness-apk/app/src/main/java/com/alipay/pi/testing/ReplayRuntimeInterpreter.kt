package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay

/** Executes SoloPi control steps against variables and UI state as they exist during replay. */
class ReplayRuntimeInterpreter(
    private val source: List<TestStep>,
    initialVariables: Map<String, String> = emptyMap()
) {
    interface Hooks {
        /** Returns false when replay must abort after this executable step. */
        suspend fun execute(step: TestStep): Boolean
        /** Whether the last step passed, independently of continueOnFailure. */
        fun lastExecutionSucceeded(): Boolean = true
        /** Returns an error before a legacy search group changes the target, if unavailable. */
        fun legacySearchPreflightError(): String? = null

        /** Returns false when replay must abort after recording an internal step result. */
        suspend fun recordInternal(
            step: TestStep,
            passed: Boolean,
            error: String? = null,
            observed: String? = null,
            executionDurationMs: Long = 0
        ): Boolean

        suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>?
        suspend fun loadParameters(url: String): Map<String, String>
        fun recordDecision(step: TestStep, value: Boolean, completedIterations: Int?) = Unit
    }

    data class Result(
        val variables: Map<String, String>,
        val completed: Boolean,
        val executedSteps: Int
    )

    private enum class Signal { NONE, BREAK, CONTINUE, FINISH, ABORT }

    private val variables = initialVariables.toMutableMap()
    private val providerUploadUrls = mutableMapOf<String, String>()
    private var legacyLocatorMode = (source.firstOrNull()?.arguments?.get("legacy_initial_mode") as? String)
        ?.also { require(it in setOf("accessibilityMode", "captureMode")) { "Unsupported initial SoloPi mode" } }
        ?: "accessibilityMode"
    private var executedSteps = 0

    suspend fun run(hooks: Hooks): Result {
        val signal = executeRange(0, source.size, inLoop = false, hooks)
        return Result(
            variables = variables.toMap(),
            completed = signal != Signal.ABORT,
            executedSteps = executedSteps
        )
    }

    private suspend fun executeRange(
        start: Int,
        endExclusive: Int,
        inLoop: Boolean,
        hooks: Hooks
    ): Signal {
        var index = start
        var activeInputEnd = -1
        while (index < endExclusive) {
            currentCoroutineContext().ensureActive()
            val step = source[index]
            if (step.waitBeforeMs > 0) delay(step.waitBeforeMs)
            var consumedScope = 0
            val signal = when (step.toolName) {
                ReplayControlFlow.SET_VARIABLE -> internal(step, hooks) {
                    val name = applyVariable(step, emptyMap())
                    "$name=${variables[name]}"
                }
                ReplayControlFlow.SET_NODE_VARIABLE -> internal(step, hooks) {
                    if (step.arguments.containsKey("node_field")) {
                        require((step.arguments["locator"] as? Map<*, *>)?.get("require_non_sensitive") == true) {
                            "Node variable requires a sensitive-node guard"
                        }
                    }
                    val node = requireNode(step, hooks)
                    val name = applyVariable(step, node)
                    "$name=${variables[name]}"
                }
                ReplayControlFlow.LOAD_VARIABLES -> internal(step, hooks) {
                    val url = ReplayControlFlow.substitute(requiredString(step, "url"), variables)
                    require(!url.contains("\${")) { "Parameter URL contains an unresolved variable" }
                    val loaded = hooks.loadParameters(url)
                    variables.putAll(loaded)
                    "loaded ${loaded.size} parameter(s)"
                }
                ReplayControlFlow.CHECK -> internal(step, hooks) {
                    check(evaluateCheck(step, hooks)) { "Check failed: ${requiredString(step, "expression")}" }
                    "check passed"
                }
                ReplayControlFlow.ASSERT_NODE -> internal(step, hooks) {
                    if (step.arguments["recorded_node_assertion"] == true) {
                        require((step.arguments["locator"] as? Map<*, *>)?.get("require_non_sensitive") == true) {
                            "Recorded node assertion requires a sensitive-node guard"
                        }
                    }
                    val node = requireNode(step, hooks)
                    val field = step.arguments["field"]?.toString()
                    val observed = if (field == null) node["subtreeText"] ?: node["text"].orEmpty() else {
                        require(field in setOf("text", "description", "resourceId")) { "Unsupported node assertion field" }
                        node[field] ?: throw IllegalStateException("Node assertion field unavailable: $field")
                    }
                    val expected = ReplayControlFlow.substitute(requiredString(step, "expected"), variables, node)
                    val mode = step.arguments["mode"]?.toString()?.let { ReplayControlFlow.substitute(it, variables, node) }
                    check(LegacySoloPiNodeAssertion.matches(observed, expected, mode)) {
                        "Node assertion failed: expected '$expected', observed '$observed'"
                    }
                    "node assertion passed: $observed"
                }
                ReplayControlFlow.CHANGE_MODE -> internal(step, hooks) {
                    val mode = ReplayControlFlow.substitute(requiredString(step, "mode"), variables)
                    require(mode in setOf("accessibilityMode", "captureMode")) { "Unsupported SoloPi mode: $mode" }
                    legacyLocatorMode = mode
                    "legacy locator mode '$mode' selected"
                }
                ReplayControlFlow.FINISH -> {
                    val keepGoing = hooks.recordInternal(step, passed = true, observed = "case finished")
                    if (keepGoing) Signal.FINISH else Signal.ABORT
                }
                ReplayControlFlow.IF -> {
                    val scope = runCatching { scopeOf(step, index, endExclusive) }.getOrElse {
                        if (it is CancellationException) throw it
                        return invalidControl(step, hooks, it.message ?: "Invalid if scope")
                    }
                    consumedScope = scope
                    val condition = runCatching { evaluateGuard(step, hooks) }.getOrElse {
                        if (it is CancellationException) throw it
                        return invalidControl(step, hooks, it.message ?: "Unable to evaluate if condition")
                    }
                    runCatching { hooks.recordDecision(step, condition, null) }
                    if (condition) executeRange(index + 1, index + 1 + scope, inLoop, hooks) else Signal.NONE
                }
                ReplayControlFlow.WHILE -> {
                    val scope = runCatching { scopeOf(step, index, endExclusive) }.getOrElse {
                        if (it is CancellationException) throw it
                        return invalidControl(step, hooks, it.message ?: "Invalid while scope")
                    }
                    consumedScope = scope
                    executeLoop(step, index, scope, hooks)
                }
                ReplayControlFlow.BREAK -> if (inLoop) Signal.BREAK else invalidControl(step, hooks, "break used outside a while block")
                ReplayControlFlow.CONTINUE -> if (inLoop) Signal.CONTINUE else invalidControl(step, hooks, "continue used outside a while block")
                else -> {
                    val resolved = runCatching { ReplayControlFlow.resolveStep(step, variables) }.getOrElse {
                        if (it is CancellationException) throw it
                        return invalidControl(step, hooks, it.message ?: "Invalid replay parameters")
                    }
                    if (nodeModeMismatch(resolved)) {
                        val inputGroup = step.arguments.containsKey("legacy_empty_input_span") || step.arguments.containsKey("legacy_input_group_span")
                        val groupSpan = legacyInputGroupSpan(step, index, endExclusive)
                        if (inputGroup && groupSpan == null) {
                            return invalidControl(step, hooks, "Invalid legacy input group")
                        }
                        val mismatch = internal(resolved, hooks) {
                            when (resolved.arguments["legacy_node_missing"]) {
                                "optional" -> "optional node not found in current locator mode"
                                "wait" -> {
                                    val timeout = number(resolved.arguments["legacy_timeout_ms"])?.toLong()
                                        ?: throw IllegalArgumentException("Invalid legacy node wait timeout")
                                    require(timeout >= 0) { "Invalid legacy node wait timeout" }
                                    delay(timeout)
                                    throw IllegalStateException("Node not found in current locator mode")
                                }
                                else -> throw IllegalStateException("Node not found in current locator mode")
                            }
                        }
                        if (mismatch != Signal.NONE) return mismatch
                        index += groupSpan ?: 1
                        continue
                    }
                    val emptyInput = resolved.arguments["legacy_empty_input_text"] as? String
                    val inputGroup = step.arguments.containsKey("legacy_empty_input_span") || step.arguments.containsKey("legacy_input_group_span")
                    val groupSpan = legacyInputGroupSpan(step, index, endExclusive)
                    if (inputGroup && groupSpan == null) {
                        return invalidControl(step, hooks, "Invalid legacy input group")
                    }
                    if (groupSpan == 4) {
                        val error = hooks.legacySearchPreflightError()
                        if (error != null) {
                            if (!hooks.recordInternal(resolved, passed = false, error = error)) return Signal.ABORT
                            index += groupSpan
                            continue
                        }
                    }
                    if (resolved.arguments.containsKey("legacy_required_input_text")) {
                        val text = resolved.arguments["legacy_required_input_text"] as? String
                            ?: return invalidControl(step, hooks, "Invalid legacy input text")
                        if (text.isEmpty()) {
                            if (!hooks.recordInternal(resolved, passed = false, error = "Legacy node input requires non-empty text")) return Signal.ABORT
                            index += requireNotNull(groupSpan)
                            continue
                        }
                    }
                    if (emptyInput != null && emptyInput.isEmpty()) {
                        val verifier = when (resolved.toolName) {
                            "phone_click_element", "phone_click_element_at" -> "phone_get_element"
                            "phone_click_image", "phone_click_image_at" -> "phone_assert_image"
                            else -> return invalidControl(step, hooks, "Empty legacy input requires a verifiable target")
                        }
                        val arguments = resolved.arguments - "legacy_empty_input_text" - "legacy_empty_input_span" -
                            "legacy_node_mode" - "legacy_node_missing" - "legacy_initial_mode" -
                            "legacy_group_index" - "legacy_group_part" - "legacy_group_size" - "fraction_x" - "fraction_y"
                        requireExecutionCapacity()
                        executedSteps++
                        if (!hooks.execute(resolved.copy(toolName = verifier, arguments = arguments))) return Signal.ABORT
                        consumedScope = 2
                        index += consumedScope + 1
                        continue
                    }
                    requireExecutionCapacity()
                    executedSteps++
                    val kind = resolved.arguments["legacy_provider_context"] as? String
                    val starts = (kind == "performance" && resolved.toolName == "start_performance_session") ||
                        (kind == "screen_recording" && resolved.toolName == "start_screen_recording")
                    val stops = (kind == "performance" && resolved.toolName == "stop_performance_session") ||
                        (kind == "screen_recording" && resolved.toolName == "stop_screen_recording")
                    val metadataUrl = (resolved.arguments["legacy_provider_url"] as? String)?.takeIf(String::isNotBlank)
                    val clean = resolved.arguments - "legacy_provider_context" - "legacy_provider_url" - "legacy_node_mode" - "legacy_node_missing" - "legacy_initial_mode" -
                        "legacy_group_index" - "legacy_group_part" - "legacy_group_size" - "legacy_empty_input_text" - "legacy_empty_input_span" - "legacy_input_group_span" - "legacy_required_input_text"
                    val arguments = if (stops && kind != null) clean + listOfNotNull(providerUploadUrls[kind]?.let { "upload_url" to it }).toMap() else clean
                    if (hooks.execute(resolved.copy(arguments = arguments))) {
                        val succeeded = hooks.lastExecutionSucceeded()
                        if (groupSpan != null) {
                            if (succeeded) activeInputEnd = index + groupSpan
                            else consumedScope = groupSpan - 1
                        } else if (!succeeded && step.toolName == "phone_legacy_replace_text" && index < activeInputEnd) {
                            consumedScope = activeInputEnd - index - 1
                            activeInputEnd = -1
                        }
                        if (starts && kind != null && hooks.lastExecutionSucceeded()) {
                            if (metadataUrl == null) providerUploadUrls.remove(kind) else providerUploadUrls[kind] = metadataUrl
                        }
                        if (stops && kind != null && hooks.lastExecutionSucceeded()) providerUploadUrls.remove(kind)
                        Signal.NONE
                    } else Signal.ABORT
                }
            }
            when (signal) {
                Signal.NONE -> Unit
                Signal.BREAK, Signal.CONTINUE, Signal.FINISH, Signal.ABORT -> return signal
            }
            index += consumedScope
            index++
        }
        return Signal.NONE
    }

    private suspend fun executeLoop(
        step: TestStep,
        index: Int,
        scope: Int,
        hooks: Hooks
    ): Signal {
        val requestedLimit = number(step.arguments["max_iterations"])?.toInt() ?: DEFAULT_MAX_LOOP_ITERATIONS
        val maxIterations = requestedLimit.coerceIn(1, ABSOLUTE_MAX_LOOP_ITERATIONS)
        val fixedCount = runCatching { ReplayControlFlow.fixedLoopCount(requiredString(step, "expression"), variables) }.getOrElse {
            if (it is CancellationException) throw it
            return invalidControl(step, hooks, it.message ?: "Unable to evaluate loop count")
        }
        var iteration = 0
        while (true) {
            val condition = runCatching { fixedCount?.let { iteration < it } ?: loopCondition(step, iteration, hooks) }.getOrElse {
                if (it is CancellationException) throw it
                return invalidControl(step, hooks, it.message ?: "Unable to evaluate while condition")
            }
            runCatching { hooks.recordDecision(step, condition, iteration) }
            if (!condition) break
            currentCoroutineContext().ensureActive()
            if (iteration >= maxIterations) {
                return invalidControl(step, hooks, "while exceeded max_iterations=$maxIterations")
            }
            iteration++
            when (val signal = executeRange(index + 1, index + 1 + scope, inLoop = true, hooks)) {
                Signal.BREAK -> return Signal.NONE
                Signal.CONTINUE, Signal.NONE -> Unit
                Signal.FINISH, Signal.ABORT -> return signal
            }
        }
        return Signal.NONE
    }

    private suspend fun evaluateGuard(step: TestStep, hooks: Hooks): Boolean {
        check(!nodeModeMismatch(step)) { "Node not found in current locator mode" }
        val expression = ReplayControlFlow.substitute(requiredString(step, "expression"), variables)
        require(!expression.startsWith("loop::")) { "loop:: guard is only valid for while" }
        if (expression.startsWith("assert::")) {
            require(expression == "assert::assert") { "Unsupported node assertion" }
            return evaluateNodeAssertion(step, hooks)
        }
        val node = if (needsNode(step, expression)) requireNode(step, hooks) else emptyMap()
        return ReplayControlFlow.evaluateCondition(expression, variables, node)
    }

    private suspend fun evaluateCheck(step: TestStep, hooks: Hooks): Boolean {
        val expression = ReplayControlFlow.substitute(requiredString(step, "expression"), variables)
        if (expression.startsWith("assert::")) {
            require(expression == "assert::assert") { "Unsupported node assertion" }
            return evaluateNodeAssertion(step, hooks)
        }
        val node = if (needsNode(step, expression)) requireNode(step, hooks) else emptyMap()
        return ReplayControlFlow.evaluateCondition(expression, variables, node)
    }

    private suspend fun evaluateNodeAssertion(step: TestStep, hooks: Hooks): Boolean {
        val node = requireNode(step, hooks)
        val observed = node["subtreeText"] ?: node["text"].orEmpty()
        val expected = ReplayControlFlow.substitute(requiredString(step, "expected"), variables, node)
        val mode = step.arguments["mode"]?.toString()?.let { ReplayControlFlow.substitute(it, variables, node) }
        return LegacySoloPiNodeAssertion.matches(observed, expected, mode)
    }

    private suspend fun loopCondition(step: TestStep, completedIterations: Int, hooks: Hooks): Boolean {
        check(!nodeModeMismatch(step)) { "Node not found in current locator mode" }
        val expression = requiredString(step, "expression")
        if (expression.startsWith("loop::")) {
            val count = expression.removePrefix("loop::").trim().toInt()
            require(count >= 0) { "loop count must be non-negative" }
            return completedIterations < count
        }
        return evaluateGuard(step, hooks)
    }

    private suspend fun requireNode(step: TestStep, hooks: Hooks): Map<String, String> {
        check(!nodeModeMismatch(step)) { "Node not found in current locator mode" }
        val resolved = ReplayControlFlow.resolveStep(step, variables)
        val raw = resolved.arguments["locator"] as? Map<*, *>
            ?: throw IllegalArgumentException("${step.toolName} requires locator")
        val locator = raw.entries.associate { it.key.toString() to it.value }
        require(locator.isNotEmpty()) { "${step.toolName} requires a non-empty locator" }
        return hooks.resolveNode(locator)
            ?: throw IllegalStateException("Node not found for ${step.toolName}: $locator")
    }

    private fun nodeModeMismatch(step: TestStep): Boolean =
        (step.arguments["legacy_node_mode"] as? String)?.let { it != legacyLocatorMode } ?: false

    private fun legacyInputGroupSpan(step: TestStep, index: Int, endExclusive: Int): Int? {
        val emptyGuard = step.arguments.containsKey("legacy_empty_input_span")
        if (emptyGuard && step.arguments.containsKey("legacy_input_group_span")) return null
        val span = number(step.arguments[if (emptyGuard) "legacy_empty_input_span" else "legacy_input_group_span"])?.toInt() ?: return null
        if (span !in 3..4 || (emptyGuard && span != 3) || index + span > endExclusive || !step.id.endsWith("-focus")) return null
        val root = step.id.removeSuffix("-focus")
        if (source[index + 1].id != "$root-input" || source[index + 1].toolName != "phone_legacy_replace_text" ||
            source[index + span - 1].id != "$root-hide-ime" || source[index + span - 1].toolName != "phone_hide_keyboard_if_visible") return null
        if (span == 4 && (source[index + 2].id != "$root-enter" || source[index + 2].toolName != "phone_press_enter" ||
                source[index + 2].arguments["legacy_editor_text"] != source[index + 1].arguments["text"])) return null
        if (emptyGuard && source[index + 1].arguments["text"] != step.arguments["legacy_empty_input_text"]) return null
        if (step.arguments.containsKey("legacy_required_input_text") &&
            (emptyGuard || span != 3 || source[index + 1].arguments["text"] != step.arguments["legacy_required_input_text"])) return null
        return span
    }

    private fun needsNode(step: TestStep, expression: String): Boolean =
        step.arguments["locator"] is Map<*, *> || expression.contains("${'$'}{node.")

    private fun applyVariable(step: TestStep, nodeFields: Map<String, String>): String {
        val name = ReplayControlFlow.assignmentName(step, variables)
        require(VARIABLE_NAME.matches(name)) { "Invalid variable name: $name" }
        val field = step.arguments["node_field"] as? String
        if (field != null) {
            require(step.toolName == ReplayControlFlow.SET_NODE_VARIABLE &&
                field in setOf("text", "description", "resourceId") &&
                ReplayControlFlow.assignmentType(step, variables) == "string" &&
                (step.arguments["locator"] as? Map<*, *>)?.get("require_non_sensitive") == true) { "Invalid node variable field" }
            variables[name] = nodeFields[field] ?: throw IllegalStateException("Node variable field unavailable: $field")
            return name
        }
        val raw = ReplayControlFlow.substitute(requiredString(step, "value"), variables, nodeFields)
        variables[name] = when (ReplayControlFlow.assignmentType(step, variables)) {
            "integer" -> ReplayControlFlow.evaluateInteger(raw).toString()
            "string" -> ReplayControlFlow.evaluateString(raw)
            else -> throw IllegalArgumentException("Unsupported variable type: ${step.arguments["type"]}")
        }
        return name
    }

    private suspend fun internal(step: TestStep, hooks: Hooks, action: suspend () -> String): Signal {
        requireExecutionCapacity()
        executedSteps++
        val startedNs = System.nanoTime()
        return runCatching { action() }.fold(
            onSuccess = { observed ->
                val elapsed = (System.nanoTime() - startedNs).coerceAtLeast(0) / 1_000_000
                if (hooks.recordInternal(step, passed = true, observed = observed, executionDurationMs = elapsed)) Signal.NONE else Signal.ABORT
            },
            onFailure = { error ->
                if (error is CancellationException) throw error
                val elapsed = (System.nanoTime() - startedNs).coerceAtLeast(0) / 1_000_000
                val keepGoing = hooks.recordInternal(step, passed = false, error = error.message ?: error.javaClass.simpleName, executionDurationMs = elapsed)
                if (keepGoing) Signal.NONE else Signal.ABORT
            }
        )
    }

    private suspend fun invalidControl(step: TestStep, hooks: Hooks, message: String): Signal {
        hooks.recordInternal(step, passed = false, error = message)
        return Signal.ABORT
    }

    private fun scopeOf(step: TestStep, index: Int, endExclusive: Int): Int {
        return ReplayControlFlow.resolvedScope(step, index, endExclusive, source, variables)
    }

    private fun requiredString(step: TestStep, key: String): String =
        step.arguments[key]?.toString()?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("${step.toolName} requires $key")

    private fun number(value: Any?): Number? = when (value) {
        is Number -> value
        is String -> value.toLongOrNull()
        else -> null
    }

    private fun requireExecutionCapacity() {
        require(executedSteps < MAX_EXECUTED_STEPS) { "Replay exceeds $MAX_EXECUTED_STEPS executed steps" }
    }

    private companion object {
        val VARIABLE_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        const val DEFAULT_MAX_LOOP_ITERATIONS = 100
        const val ABSOLUTE_MAX_LOOP_ITERATIONS = 1_000
        const val MAX_EXECUTED_STEPS = 10_000
    }
}
