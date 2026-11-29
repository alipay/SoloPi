package com.alipay.pi.testing

/**
 * Parsed intent for a test run(压测 / 多用例合并报告). Produced by [parse] from natural-language
 * input, or built directly by code. Consumed by [TestExecutionEngine.runCases].
 *
 * The retry/iterate semantics of a single case run N times(压测)and the multi-case merged report
 * are unified: both are just [caseIds] × [iterationsPerCase] → ONE [TestRun].
 */
data class RunPlan(
    val caseIds: List<String>,
    val iterationsPerCase: Int = 1,
    val runName: String? = null
) {
    val isStressTest: Boolean get() = iterationsPerCase > 1
    val isMultiCase: Boolean get() = caseIds.size > 1
}

/**
 * Lightweight natural-language → [RunPlan] parser for the stress-test / multi-case intents.
 * Recognizes Chinese iteration cues("跑/压测/重复 N 次","执行 N 遍")and optional run naming.
 * Does NOT resolve case names → ids here; callers resolve names against the case list and pass
 * concrete ids to [TestExecutionEngine.runCases]. Returning ids lets the LLM path(LLM picks cases
 * then calls run_test_plan)and the UI path(user multi-selects cases)share one engine entry.
 *
 * Example matches:
 *   "把登录用例跑 10 次"        → iterations=10
 *   "压测用例 A 5 次"            → iterations=5
 *   "重复执行 3 次"              → iterations=3
 *   "跑一遍组合用例"             → iterations=1 (default)
 */
object RunPlanner {

    // Cues that an iteration count follows. Capture digits trailing the cue.
    private val ITERATION_CUE = Regex(
        """(?:跑|执行|运行|压测|重复|重跑|迭代)[^0-9]*?(\d+)\s*(?:次|遍|轮)"""
    )
    // Bare "N 次" without a leading verb, only at end of input(avoid swallowing "第 N 步").
    private val BARE_TIMES = Regex("""(\d+)\s*次\s*$""")

    /**
     * Extract the iteration count and run-name cue from [text]. Returns 1 when no count is found.
     * Pure parse of count only — case resolution is the caller's job(see [resolveCaseIds]).
     */
    fun parseIterations(text: String): Int {
        ITERATION_CUE.find(text)?.let { return it.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1 }
        BARE_TIMES.find(text)?.let { return it.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1 }
        return 1
    }

    /**
     * Build a [RunPlan] from raw user text + the set of cases to target. Resolves nothing about
     * case names here(the caller passes concrete ids); this just sets iterations + an optional
     * run name derived from the input.
     */
    fun plan(text: String, caseIds: List<String>): RunPlan {
        val iterations = parseIterations(text)
        // Use the leading fragment of the text as a run name when it looks descriptive, else null.
        val name = text.trim().takeIf { it.isNotBlank() && it.length <= 40 }?.let { "压测:${it.take(20)}" }
            ?.takeIf { iterations > 1 } // only name stress runs explicitly
        return RunPlan(caseIds = caseIds, iterationsPerCase = iterations, runName = name)
    }
}
