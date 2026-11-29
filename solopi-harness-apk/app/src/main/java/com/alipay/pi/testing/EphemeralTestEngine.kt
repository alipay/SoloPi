package com.alipay.pi.testing

import android.util.Log
import com.alipay.pi.data.model.TestCaseSource
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.repository.TestRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Executes test steps generated on-the-fly from a natural-language goal, without persisting
 * the test case. Uses [TestCaseGenerator.generateEphemeral] to produce steps via LLM, then
 * saves a temporary [TestCaseEntity] (source = "ephemeral") so [TestExecutionEngine.runCases]
 * can execute them. After execution, the temporary case is deleted (reports are kept).
 *
 * This enables the "自然语义直接执行" flow: user says "打开支付宝搜索转账" → steps are
 * generated and run immediately without saving a permanent test case.
 */
@Singleton
class EphemeralTestEngine @Inject constructor(
    private val testCaseGenerator: TestCaseGenerator,
    private val testExecutionEngine: TestExecutionEngine,
    private val testRepository: TestRepository
) {
    companion object {
        private const val TAG = "EphemeralTestEngine"
    }

    data class EphemeralResult(
        val runId: String,
        val reportIds: List<String>,
        val steps: List<TestStep>
    )

    /**
     * Generate test steps from a natural-language goal and execute them.
     * Returns the run result, or null if generation fails.
     *
     * @param goal Natural-language test objective.
     * @param targetPackage Optional target app package (for logcat/perf filtering).
     * @param iterations Number of iterations to run (default 1).
     * @return [EphemeralResult] or null.
     */
    suspend fun executeFromNaturalLanguage(
        goal: String,
        targetPackage: String? = null,
        iterations: Int = 1
    ): EphemeralResult? {
        // 1. Generate steps via LLM (no persistence)
        val generated = testCaseGenerator.generateEphemeral(goal)
            ?: run {
                Log.w(TAG, "Ephemeral generation failed for goal: $goal")
                return null
            }

        if (generated.steps.isEmpty()) {
            Log.w(TAG, "Ephemeral generation produced 0 steps for goal: $goal")
            return null
        }

        Log.i(TAG, "Ephemeral: generated ${generated.steps.size} steps for goal: $goal")

        // 2. Save a temporary test case so TestExecutionEngine.executeOnce can read it
        val tempCaseId = testRepository.saveCase(
            name = generated.name,
            intent = goal,
            steps = generated.steps,
            targetPackage = targetPackage,
            source = TestCaseSource.EPHEMERAL
        )

        // 3. Execute
        val runId = try {
            testExecutionEngine.runCases(
                caseIds = listOf(tempCaseId),
                iterationsPerCase = iterations,
                runName = generated.name
            )
        } catch (e: Exception) {
            Log.w(TAG, "Ephemeral execution failed", e)
            // Clean up temp case
            testRepository.deleteCase(tempCaseId)
            return null
        }

        // 4. Collect report IDs before deleting the temp case
        val reports = testRepository.getReportsByRun(runId)
        val reportIds = reports.map { it.id }

        // 5. Delete the temporary test case (reports remain with caseId = tempCaseId but
        //    the FK constraint was removed, so this is safe)
        try {
            testRepository.deleteCase(tempCaseId)
            // Since FK is removed, reports are NOT cascade-deleted; re-tag caseId to "ephemeral"
            // Reports will have the old tempCaseId but that's fine — they're still viewable
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete ephemeral case $tempCaseId", e)
        }

        Log.i(TAG, "Ephemeral: execution complete, runId=$runId, ${reportIds.size} reports")
        return EphemeralResult(runId = runId, reportIds = reportIds, steps = generated.steps)
    }
}