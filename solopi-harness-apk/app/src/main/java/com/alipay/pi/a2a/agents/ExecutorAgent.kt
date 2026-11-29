package com.alipay.pi.a2a.agents

import android.util.Log
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.a2a.A2ATask
import com.alipay.pi.a2a.A2ATaskHandler
import com.alipay.pi.a2a.A2ATaskResult
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.testing.TestExecutionEngine
import com.google.gson.JsonObject

/**
 * Executor specialist: runs test cases through the existing [TestExecutionEngine]. Deterministic —
 * no LLM. Supports two intents:
 *  - "execute_case": run one case once (or N times = stress) under a [runId] the orchestrator
 *    chose, so multi-case / multi-specialist runs aggregate into a single TestRun.
 *  - "run_cases": run a batch of cases under one runId (= runCases wrapper for convenience).
 *
 * Returns the runId + per-iteration pass/fail counts and any first error, so the Dispatcher can
 * feed failures to the Corrector.
 */
class ExecutorAgent(
    private val executionEngine: TestExecutionEngine,
    private val testRepository: TestRepository
) : A2ATaskHandler {

    companion object { private const val TAG = "A2A.Executor" }

    override val agentId = A2ARole.EXECUTOR
    override val card = A2AAgentCard(
        id = A2ARole.EXECUTOR, name = "执行用例 Agent", role = A2ARole.EXECUTOR,
        description = "执行测试用例步骤，确定性，无需 LLM",
        capabilities = listOf("execute_case", "run_cases", "run_report"),
        isLocal = true
    )

    override suspend fun handle(task: A2ATask): A2ATaskResult = when (task.intent) {
        "execute_case" -> executeCase(task)
        "run_cases" -> runCases(task)
        "run_report" -> reportRunResult(task)
        else -> A2ATaskResult.fail("Executor: unknown intent '${task.intent}'")
    }

    private suspend fun executeCase(task: A2ATask): A2ATaskResult {
        val caseId = task.payload.get("caseId")?.asString
            ?: return A2ATaskResult.fail("execute_case: caseId required")
        val iterations = task.payload.get("iterations")?.asInt?.coerceAtLeast(1) ?: 1
        val runId = task.payload.get("runId")?.asString
        val runName = task.payload.get("runName")?.asString
        return try {
            val actualRunId = executionEngine.runCases(listOf(caseId), iterations, runName, runId ?: "")
            reportResult(actualRunId)
        } catch (e: Exception) {
            Log.w(TAG, "execute_case failed", e)
            A2ATaskResult.fail("execute_case: ${e.message}")
        }
    }

    private suspend fun runCases(task: A2ATask): A2ATaskResult {
        val caseIds = task.payload.get("caseIds")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { v -> v.isJsonPrimitive }?.asString }
            ?: return A2ATaskResult.fail("run_cases: caseIds[] required")
        if (caseIds.isEmpty()) return A2ATaskResult.fail("run_cases: empty caseIds")
        val iterations = task.payload.get("iterations")?.asInt?.coerceAtLeast(1) ?: 1
        val runId = task.payload.get("runId")?.asString
        val runName = task.payload.get("runName")?.asString
        return try {
            val actualRunId = executionEngine.runCases(caseIds, iterations, runName, runId ?: "")
            reportResult(actualRunId)
        } catch (e: Exception) {
            Log.w(TAG, "run_cases failed", e)
            A2ATaskResult.fail("run_cases: ${e.message}")
        }
    }

    /** Re-report a previously completed run's results (used by Dispatcher after ephemeral execution). */
    private suspend fun reportRunResult(task: A2ATask): A2ATaskResult {
        val runId = task.payload.get("runId")?.asString
            ?: return A2ATaskResult.fail("run_report: runId required")
        return reportResult(runId)
    }

    private suspend fun reportResult(runId: String): A2ATaskResult {
        val run = testRepository.getRun(runId)
        val reports = testRepository.getReportsByRun(runId)
        val failReport = reports.firstOrNull { it.status == TestStatus.FAILED || it.status == TestStatus.ABORTED }
        val data = JsonObject().apply {
            addProperty("runId", runId)
            addProperty("status", run?.status ?: "unknown")
            addProperty("passedIterations", run?.passedIterations ?: 0)
            addProperty("totalIterations", run?.totalIterations ?: reports.size)
            addProperty("firstError", failReport?.errorMsg)
            add("reportIds", com.google.gson.JsonArray().apply { reports.forEach { add(it.id) } })
        }
        val summary = "执行完成：${run?.status} (${run?.passedIterations}/${run?.totalIterations} 迭代)"
        return A2ATaskResult.ok(summary, data)
    }
}
