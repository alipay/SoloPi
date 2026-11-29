package com.alipay.pi.a2a.agents

import android.util.Log
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.a2a.A2ALlmCaller
import com.alipay.pi.a2a.A2ARegistry
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.a2a.A2ATask
import com.alipay.pi.a2a.A2ATaskHandler
import com.alipay.pi.a2a.A2ATaskResult
import com.alipay.pi.testing.RunPlanner
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

/**
 * Dispatcher (orchestrator) specialist: turns a natural-language goal into a coordinated multi-
 * agent test run using its OWN model ([A2ALlmCaller] + [A2AAgentCard.modelProfileId]), then drives
 * the other specialists via [A2ARegistry.sendTask] — this is the inter-agent communication path.
 *
 * Flow (intent "orchestrate"):
 *  1. Resolve a [com.alipay.pi.testing.RunPlan]: LLM picks case(s) + iteration count from the goal
 *     text + a supplied candidate-case list. (Falls back to RunPlanner regex if LLM declines.)
 *  2. For each case: sendTask(EXECUTOR, execute_case) → runs it under one shared runId.
 *  3. sendTask(PERFORMANCE, aggregate) → run-level perf summary.
 *  4. For any failing iteration: sendTask(ASSERTOR, rejudge_report) + sendTask(CORRECTOR,
 *     suggest_fix) → independent re-judge + fix proposal.
 *  5. Aggregate everything into one result object (runId, pass counts, corrections).
 *
 * Flow (intent "orchestrate_ephemeral"):
 *  Generate test steps on-the-fly from natural language → execute → full 5-Agent pipeline.
 *
 * Flow (intent "orchestrate_with_save"):
 *  Generate test steps from natural language → **auto-save as permanent case** → execute →
 *  full 5-Agent pipeline (Assertor judges anomalies, Performance collects metrics,
 *  Corrector checks historical cases and auto-corrects if match found).
 *
 * Each specialist uses its own model/identity (set via their card); the Dispatcher uses its own.
 * Per spec, all 5 specialists participate in the orchestration — satisfying "多Agent相互通讯".
 */
class DispatcherAgent(
    private val registry: A2ARegistry,
    private val llmCaller: A2ALlmCaller,
    private val ephemeralTestEngine: com.alipay.pi.testing.EphemeralTestEngine? = null,
    private val testCaseGenerator: com.alipay.pi.testing.TestCaseGenerator? = null,
    private val runPlannerHint: RunPlanner = RunPlanner
) : A2ATaskHandler {

    companion object { private const val TAG = "A2A.Dispatcher" }

    override val agentId = A2ARole.DISPATCHER
    override val card = A2AAgentCard(
        id = A2ARole.DISPATCHER, name = "任务分发 Agent", role = A2ARole.DISPATCHER,
        description = "解析测试目标、调度执行/性能/断言/修正各 Agent 并汇总结果，使用独立配置的模型。支持自然语言临时执行(orchestrate_ephemeral)和自动保存执行(orchestrate_with_save)。",
        capabilities = listOf("orchestrate", "orchestrate_ephemeral", "orchestrate_with_save"),
        isLocal = true
    )

    private val planSystemPrompt = """你是一个测试任务编排器。用户给你一句测试目标，以及一组候选测试用例（id + 名称 + 意图）。
你要决定：选哪些用例、每个用例执行几次。只回复 JSON，不要额外文字：
{"caseIds":["要选的用例id"],"iterations":次数,"runName":"给这次运行起个短名"}
- iterations 默认 1；用户说"压测/跑N次/重复N次"时取 N。
- 从候选里挑与目标语义最相关的用例；可多选。
- 拿不准就选全部候选、iterations=1。"""

    override suspend fun handle(task: A2ATask): A2ATaskResult = when (task.intent) {
        "orchestrate" -> orchestrate(task)
        "orchestrate_ephemeral" -> orchestrateEphemeral(task)
        "orchestrate_with_save" -> orchestrateWithSave(task)
        else -> A2ATaskResult.fail("Dispatcher: unknown intent '${task.intent}'")
    }

    private suspend fun orchestrate(task: A2ATask): A2ATaskResult {
        val goal = task.payload.get("goal")?.asString
            ?: return A2ATaskResult.fail("orchestrate: goal required")
        val candidates = task.payload.get("candidates")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { v -> v.isJsonObject }?.asJsonObject }
            ?: emptyList()

        // 1) [Dispatcher] Plan: LLM picks cases + iterations (fallback to regex on the goal).
        val plan = resolvePlan(goal, candidates)
            ?: return A2ATaskResult.fail("orchestrate: could not resolve a plan from goal")
        Log.i(TAG, "orchestrate plan: cases=${plan.caseIds} iters=${plan.iterationsPerCase}")

        val runId = UUID.randomUUID().toString()

        // 2) [Dispatcher → Executor] Execute each case under the shared runId.
        val execResults = mutableListOf<A2ATaskResult>()
        for (caseId in plan.caseIds) {
            val payload = JsonObject().apply {
                addProperty("caseId", caseId)
                addProperty("iterations", plan.iterationsPerCase)
                addProperty("runId", runId)
                plan.runName?.let { addProperty("runName", it) }
            }
            execResults += registry.sendTask(A2ARole.EXECUTOR, agentId, "execute_case", payload)
        }

        // 3) [Dispatcher → Performance] Aggregate performance across the run.
        val perfPayload = JsonObject().apply { addProperty("runId", runId) }
        val perfResult = registry.sendTask(A2ARole.PERFORMANCE, agentId, "aggregate", perfPayload)

        // 3.5) [Dispatcher → LogcatAnalyzer] Analyze the aggregate logcat for the run.
        val logcatPayload = JsonObject().apply { addProperty("runId", runId) }
        val logcatResult = registry.sendTask(A2ARole.LOGCAT_ANALYZER, agentId, "analyze_logcat_run", logcatPayload)

        // 4) [Dispatcher → Assertor] For all reports, re-judge failures to detect anomalies.
        val assertorResults = mutableListOf<JsonObject>()
        val allReports = collectAllReportsForRun(runId)
        for (fr in allReports) {
            val rjPayload = JsonObject().apply { addProperty("reportId", fr.reportId); addProperty("caseId", fr.caseId) }
            val assertResult = registry.sendTask(A2ARole.ASSERTOR, agentId, "rejudge_report", rjPayload)
            assertResult.data.takeIf { it.size() > 0 }?.let { assertorResults += it }
        }

        // 5) [Dispatcher → Corrector] For failing iterations: check historical cases + auto-fix.
        val corrections = mutableListOf<JsonObject>()
        val failedReports = allReports.filter { it.error != null }
        for (fr in failedReports) {
            val fixPayload = JsonObject().apply {
                addProperty("caseId", fr.caseId)
                addProperty("reportId", fr.reportId)
                addProperty("error", fr.error ?: "")
            }
            val fix = registry.sendTask(A2ARole.CORRECTOR, agentId, "auto_fix", fixPayload)
            fix.data.takeIf { it.size() > 0 }?.let { corrections += it }
        }

        // 6) Summarize.
        val failedCount = failedReports.size
        val data = JsonObject().apply {
            addProperty("runId", runId)
            addProperty("iterations", plan.iterationsPerCase)
            add("caseCount", com.google.gson.JsonPrimitive(plan.caseIds.size))
            addProperty("execOk", execResults.count { it.success })
            addProperty("execFailed", execResults.count { !it.success })
            add("perf", perfResult.data)
            add("logcatAnalysis", logcatResult.data)
            add("assertorResults", com.google.gson.JsonArray().apply { assertorResults.forEach { add(it) } })
            add("corrections", com.google.gson.JsonArray().apply { corrections.forEach { add(it) } })
        }
        val summary = "编排完成：${plan.caseIds.size} 用例 × ${plan.iterationsPerCase}，" +
            "执行 ${execResults.count { it.success }} 成功 / ${execResults.count { !it.success }} 失败，" +
            "异常 ${failedCount} 条，修正 ${corrections.size} 条"
        return A2ATaskResult.ok(summary, data)
    }

    /**
     * Ephemeral orchestration: generate test steps from a natural-language goal on-the-fly,
     * execute them via the full A2A pipeline, and return results — without persisting the test case.
     *
     * Pipeline: Dispatcher分发 → Executor执行 → Performance性能采集 → LogcatAnalyzer日志分析 → Assertor断言判定 → Corrector历史用例检查+修正
     */
    private suspend fun orchestrateEphemeral(task: A2ATask): A2ATaskResult {
        val goal = task.payload.get("goal")?.asString
            ?: return A2ATaskResult.fail("orchestrate_ephemeral: goal required")
        val iterations = task.payload.get("iterations")?.asInt?.coerceAtLeast(1) ?: 1
        val targetPackage = task.payload.get("targetPackage")?.asString

        val engine = ephemeralTestEngine
            ?: return A2ATaskResult.fail("orchestrate_ephemeral: EphemeralTestEngine not available")

        // 1) [Dispatcher → Executor] Generate + execute ephemeral steps
        val result = engine.executeFromNaturalLanguage(goal, targetPackage, iterations)
            ?: return A2ATaskResult.fail("orchestrate_ephemeral: failed to generate/execute steps for goal")

        val runId = result.runId

        // 2) [Dispatcher → Performance] Aggregate performance across the run
        val perfPayload = JsonObject().apply { addProperty("runId", runId) }
        val perfResult = registry.sendTask(A2ARole.PERFORMANCE, agentId, "aggregate", perfPayload)

        // 2.5) [Dispatcher → LogcatAnalyzer] Analyze the aggregate logcat for the run
        val logcatPayload = JsonObject().apply { addProperty("runId", runId) }
        val logcatResult = registry.sendTask(A2ARole.LOGCAT_ANALYZER, agentId, "analyze_logcat_run", logcatPayload)

        // 3) [Dispatcher → Assertor] For all reports, re-judge failures
        val assertorResults = mutableListOf<JsonObject>()
        val allReports = collectAllReportsForRun(runId)
        for (fr in allReports) {
            val rjPayload = JsonObject().apply { addProperty("reportId", fr.reportId); addProperty("caseId", fr.caseId) }
            val assertResult = registry.sendTask(A2ARole.ASSERTOR, agentId, "rejudge_report", rjPayload)
            assertResult.data.takeIf { it.size() > 0 }?.let { assertorResults += it }
        }

        // 4) [Dispatcher → Corrector] For failing iterations: check historical cases + auto-fix
        val corrections = mutableListOf<JsonObject>()
        val failedReports = allReports.filter { it.error != null }
        for (fr in failedReports) {
            val fixPayload = JsonObject().apply {
                addProperty("caseId", fr.caseId)
                addProperty("reportId", fr.reportId)
                addProperty("error", fr.error ?: "")
            }
            val fix = registry.sendTask(A2ARole.CORRECTOR, agentId, "auto_fix", fixPayload)
            fix.data.takeIf { it.size() > 0 }?.let { corrections += it }
        }

        // 5) Summarize
        val data = JsonObject().apply {
            addProperty("runId", runId)
            addProperty("ephemeral", true)
            addProperty("iterations", iterations)
            addProperty("stepCount", result.steps.size)
            add("perf", perfResult.data)
            add("logcatAnalysis", logcatResult.data)
            add("assertorResults", com.google.gson.JsonArray().apply { assertorResults.forEach { add(it) } })
            add("corrections", com.google.gson.JsonArray().apply { corrections.forEach { add(it) } })
        }
        val failedCount = failedReports.size
        val summary = "临时执行完成：${result.steps.size} 步骤 × $iterations，" +
            "异常 ${failedCount} 条，修正 ${corrections.size} 条"
        return A2ATaskResult.ok(summary, data)
    }

    /**
     * Orchestrate with auto-save: generate test steps from a natural-language goal,
     * **automatically save as a permanent test case** (no save button click needed),
     * then execute via the full A2A pipeline.
     *
     * Pipeline: Dispatcher分发/生成 → 自动保存用例 → Executor执行 → Performance性能采集
     *           → LogcatAnalyzer日志分析 → Assertor断言判定 → Corrector历史用例检查+修正
     */
    private suspend fun orchestrateWithSave(task: A2ATask): A2ATaskResult {
        val goal = task.payload.get("goal")?.asString
            ?: return A2ATaskResult.fail("orchestrate_with_save: goal required")
        val iterations = task.payload.get("iterations")?.asInt?.coerceAtLeast(1) ?: 1
        val targetPackage = task.payload.get("targetPackage")?.asString

        val generator = testCaseGenerator
            ?: return A2ATaskResult.fail("orchestrate_with_save: TestCaseGenerator not available")

        // 1) [Dispatcher] Generate and auto-save the test case (no save button needed)
        val genResult = generator.generateAndSave(goal, targetPackage = targetPackage)
            ?: return A2ATaskResult.fail("orchestrate_with_save: failed to generate test case for goal")

        val caseId = genResult.caseId
        Log.i(TAG, "orchestrate_with_save: case auto-saved, id=$caseId, steps=${genResult.stepCount}")

        val runId = UUID.randomUUID().toString()

        // 2) [Dispatcher → Executor] Execute the auto-saved case under the shared runId
        val execPayload = JsonObject().apply {
            addProperty("caseId", caseId)
            addProperty("iterations", iterations)
            addProperty("runId", runId)
            addProperty("runName", genResult.name)
        }
        val execResult = registry.sendTask(A2ARole.EXECUTOR, agentId, "execute_case", execPayload)

        // 3) [Dispatcher → Performance] Aggregate performance across the run
        val perfPayload = JsonObject().apply { addProperty("runId", runId) }
        val perfResult = registry.sendTask(A2ARole.PERFORMANCE, agentId, "aggregate", perfPayload)

        // 3.5) [Dispatcher → LogcatAnalyzer] Analyze the aggregate logcat for the run
        val logcatPayload = JsonObject().apply { addProperty("runId", runId) }
        val logcatResult = registry.sendTask(A2ARole.LOGCAT_ANALYZER, agentId, "analyze_logcat_run", logcatPayload)

        // 4) [Dispatcher → Assertor] For all reports, re-judge to detect anomalies
        val assertorResults = mutableListOf<JsonObject>()
        val allReports = collectAllReportsForRun(runId)
        for (fr in allReports) {
            val rjPayload = JsonObject().apply { addProperty("reportId", fr.reportId); addProperty("caseId", fr.caseId) }
            val assertResult = registry.sendTask(A2ARole.ASSERTOR, agentId, "rejudge_report", rjPayload)
            assertResult.data.takeIf { it.size() > 0 }?.let { assertorResults += it }
        }

        // 5) [Dispatcher → Corrector] For failing iterations: check historical cases + auto-fix
        val corrections = mutableListOf<JsonObject>()
        val failedReports = allReports.filter { it.error != null }
        for (fr in failedReports) {
            val fixPayload = JsonObject().apply {
                addProperty("caseId", fr.caseId)
                addProperty("reportId", fr.reportId)
                addProperty("error", fr.error ?: "")
                addProperty("goal", goal)
            }
            val fix = registry.sendTask(A2ARole.CORRECTOR, agentId, "auto_fix", fixPayload)
            fix.data.takeIf { it.size() > 0 }?.let { corrections += it }
        }

        // 6) Summarize
        val failedCount = failedReports.size
        val data = JsonObject().apply {
            addProperty("runId", runId)
            addProperty("caseId", caseId)
            addProperty("caseAutoSaved", true)
            addProperty("iterations", iterations)
            addProperty("stepCount", genResult.stepCount)
            add("perf", perfResult.data)
            add("logcatAnalysis", logcatResult.data)
            add("assertorResults", com.google.gson.JsonArray().apply { assertorResults.forEach { add(it) } })
            add("corrections", com.google.gson.JsonArray().apply { corrections.forEach { add(it) } })
        }
        val summary = "自动生成+执行完成：${genResult.name}，${genResult.stepCount} 步骤 × $iterations，" +
            "异常 ${failedCount} 条，修正 ${corrections.size} 条"
        return A2ATaskResult.ok(summary, data)
    }

    private data class ReportInfo(val reportId: String, val caseId: String, val error: String?)

    /**
     * Collect all report info for a run via the Executor agent.
     * Each [ReportInfo] carries reportId, caseId, and error (if the report failed).
     * Used by both ephemeral and persist-case orchestration flows.
     */
    private suspend fun collectAllReportsForRun(runId: String): List<ReportInfo> {
        val payload = JsonObject().apply { addProperty("runId", runId) }
        val execResult = registry.sendTask(A2ARole.EXECUTOR, agentId, "run_report", payload)
        val out = mutableListOf<ReportInfo>()
        val reportIds = execResult.data.get("reportIds")?.takeIf { it.isJsonArray && !it.isJsonNull }?.asJsonArray ?: return out
        val firstErr = execResult.data.get("firstError")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
        for (rid in reportIds) {
            val id = rid.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString ?: continue
            out += ReportInfo(id, caseId = "", error = firstErr)
        }
        return out
    }

    private data class FailedReport(val reportId: String, val caseId: String, val error: String?)

    private fun collectFailedReportIds(execResults: List<A2ATaskResult>): List<FailedReport> {
        val out = mutableListOf<FailedReport>()
        for (r in execResults) {
            val reportIds = r.data.get("reportIds")?.takeIf { it.isJsonArray && !it.isJsonNull }?.asJsonArray ?: continue
            for (rid in reportIds) {
                val id = rid.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString ?: continue
                val firstErr = r.data.get("firstError")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
                out += FailedReport(id, caseId = "", error = firstErr)
            }
        }
        return out
    }

    /** Ask the Dispatcher's model to produce a {caseIds, iterations, runName} plan. */
    private suspend fun resolvePlan(goal: String, candidates: List<JsonObject>): RunPlannerRun? {
        if (candidates.isEmpty()) {
            // No candidates supplied — can't pick cases. Caller should pass them.
            return null
        }
        val candBlock = candidates.joinToString("\n") { c ->
            val id = c.get("id")?.asString ?: ""
            val name = c.get("name")?.asString ?: ""
            val intent = c.get("intent")?.asString ?: ""
            "- id=$id | 名称=$name | 意图=$intent"
        }
        val userPrompt = "目标：$goal\n\n候选用例：\n$candBlock\n\n请选出要跑的用例和次数。"
        val prompt = llmCaller.resolvePrompt(card, planSystemPrompt)
        val raw = llmCaller.complete(card, prompt, userPrompt)
        if (raw != null) {
            parsePlanJson(raw)?.let { return it }
        }
        // Fallback: regex-extract iterations from the goal, select all candidates.
        val iters = runPlannerHint.parseIterations(goal)
        return SimpleRun(candidates.mapNotNull { it.get("id")?.asString }.filter { it.isNotBlank() }, iters, null)
    }

    private fun parsePlanJson(raw: String): RunPlannerRun? {
        return try {
            val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
            if (start !in 0..end) null
            else {
                val o = JsonParser.parseString(raw.substring(start, end + 1)).asJsonObject
                val ids = o.get("caseIds")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { it.takeIf { v -> v.isJsonPrimitive }?.asString } ?: emptyList()
                val iters = o.get("iterations")?.asInt?.coerceAtLeast(1) ?: 1
                val name = o.get("runName")?.asString
                if (ids.isEmpty()) null else SimpleRun(ids, iters, name)
            }
        } catch (e: Exception) { Log.w(TAG, "parsePlanJson", e); null }
    }

    // Minimal plan shape (decoupled from RunPlanner.RunPlan which needs caseIds resolved upstream).
    private interface RunPlannerRun {
        val caseIds: List<String>
        val iterationsPerCase: Int
        val runName: String?
    }
    private data class SimpleRun(
        override val caseIds: List<String>,
        override val iterationsPerCase: Int,
        override val runName: String?
    ) : RunPlannerRun
}
