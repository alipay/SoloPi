package com.alipay.pi.a2a.agents

import android.util.Log
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.a2a.A2ATask
import com.alipay.pi.a2a.A2ATaskHandler
import com.alipay.pi.a2a.A2ATaskResult
import com.alipay.pi.data.model.TestAssertion
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.testing.ScreenshotJudge
import com.alipay.pi.testing.TestAssertionEvaluator
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

/**
 * Assertor specialist: evaluates assertions independently of the replay engine. Useful for the
 * Dispatcher to re-judge a step's pass/fail conclusion (defense against a flaky first verdict).
 *
 * Intents:
 *  - "judge_screenshot": capture a fresh screenshot and ask [ScreenshotJudge] whether [expectation]
 *    holds. Independent LLM call (uses the active model — assertors may override per M9 design via
 *    card.modelProfileId once judges route through A2ALlmCaller; ScreenshotJudge stays direct for
 *    now, consistent with the engine path).
 *  - "assert_element"/"assert_text": query the current UI tree via SkillRegistry and apply
 *    [TestAssertionEvaluator] (pure logic, no LLM).
 *  - "rejudge_report": pull a stored report's failing step screenshot + assertion and re-check.
 *
 * Takes [SkillRegistry] by constructor (not @Inject) — registered after the registry exists, like
 * TestAssertionSkill, to avoid the construction-time cycle.
 */
class AssertorAgent(
    private val skillRegistry: SkillRegistry,
    private val screenshotJudge: ScreenshotJudge,
    private val testRepository: TestRepository
) : A2ATaskHandler {

    companion object {
        private const val TAG = "A2A.Assertor"
        private const val DATA_URI_PREFIX = "data:image/png;base64,"
    }

    override val agentId = A2ARole.ASSERTOR
    override val card = A2AAgentCard(
        id = A2ARole.ASSERTOR, name = "断言 Agent", role = A2ARole.ASSERTOR,
        description = "判定用例步骤是否符合预期，截图视觉判定 + UI 树元素/文本断言",
        capabilities = listOf("judge_screenshot", "assert_element", "assert_text", "rejudge_report"),
        isLocal = true
    )

    override suspend fun handle(task: A2ATask): A2ATaskResult = when (task.intent) {
        "judge_screenshot" -> judgeScreenshot(task)
        "assert_element", "assert_text" -> assertLocal(task)
        "rejudge_report" -> rejudgeReport(task)
        else -> A2ATaskResult.fail("Assertor: unknown intent '${task.intent}'")
    }

    private suspend fun judgeScreenshot(task: A2ATask): A2ATaskResult {
        val expectation = task.payload.get("expectation")?.asString
            ?: return A2ATaskResult.fail("judge_screenshot: expectation required")
        val dataUri = captureScreenshotDataUri()
            ?: return A2ATaskResult.fail("judge_screenshot: screenshot capture failed")
        val verdict = screenshotJudge.judge(dataUri, expectation)
        val data = JsonObject().apply {
            addProperty("passed", verdict.passed)
            addProperty("status", verdict.status.name)
            addProperty("conclusive", verdict.conclusive)
            addProperty("reason", verdict.reason)
        }
        val content = if (verdict.passed) "断言通过" else "断言未通过：${verdict.reason ?: ""}"
        // success reflects the assertion verdict, not the call — a false assertion is still a
        // successfully-processed task; callers read data.passed for the verdict.
        return A2ATaskResult(success = true, content = content, data = data)
    }

    private suspend fun assertLocal(task: A2ATask): A2ATaskResult {
        val assertionType = task.intent  // assert_element | assert_text
        val params = JsonObject().apply {
            task.payload.entrySet().forEach { (k, v) -> add(k, v) }
        }
        val assertion = TestAssertion(type = if (assertionType == "assert_element") "element_exists" else "text_contains", params = decodeParams(params))
        val ui = queryUiTree() ?: return A2ATaskResult.fail("assert: UI tree unavailable")
        val verdict = TestAssertionEvaluator.evaluate(assertion, ui, priorToolErrored = false, priorToolContent = "")
        val data = JsonObject().apply {
            addProperty("passed", verdict.passed)
            addProperty("reason", verdict.reason)
        }
        val content = if (verdict.passed) "断言通过" else "断言未通过：${verdict.reason ?: ""}"
        return A2ATaskResult(success = true, content = content, data = data)
    }

    private suspend fun rejudgeReport(task: A2ATask): A2ATaskResult {
        val reportId = task.payload.get("reportId")?.asString
            ?: return A2ATaskResult.fail("rejudge_report: reportId required")
        val report = testRepository.getReport(reportId)
            ?: return A2ATaskResult.fail("rejudge_report: report not found")
        val steps = testRepository.getSteps(report.caseId)
        val results = testRepository.getStepResults(reportId)
        val failed = results.firstOrNull { it.status == "failed" }
        val data = JsonObject().apply {
            addProperty("reportId", reportId)
            addProperty("overallStatus", report.status)
            addProperty("failedStep", failed?.stepId)
            addProperty("failedError", failed?.error)
            add("screenshotPaths", com.google.gson.JsonArray().apply { results.forEach { it.screenshotPath?.let { p -> add(p) } } })
        }
        // Heuristic re-judge: if the case has a screenshot_judge step, re-run it fresh.
        val judgeStep = steps.firstOrNull { it.assertion?.type == "screenshot_judge" }
        val re = if (judgeStep != null) {
            val exp = judgeStep.assertion!!.params["expectation"]?.toString() ?: ""
            val v = captureScreenshotDataUri()?.let { screenshotJudge.judge(it, exp) }
            v?.let { JsonObject().apply {
                addProperty("reJudgedPassed", it.passed)
                addProperty("reJudgedStatus", it.status.name)
                addProperty("reJudgedReason", it.reason)
            } }
        } else null
        re?.let { data.add("rejudge", it) }
        return A2ATaskResult.ok("复核完成：原状态=${report.status}${re?.let { "；重新判定=${it.get("reJudgedPassed")}" } ?: ""}", data)
    }

    private fun decodeParams(obj: JsonObject): Map<String, Any?> = obj.entrySet().associate { it.key to it.value?.let { v -> if (v.isJsonPrimitive) v.asString else v.toString() } }

    private suspend fun captureScreenshotDataUri(): String? = try {
        val call = ToolCall(id = UUID.randomUUID().toString(), name = "phone_screenshot", arguments = JsonObject())
        val r = skillRegistry.executeTool(call)
        if (r.isError) null
        else JsonParser.parseString(r.content).asJsonObject.get("message")?.asString?.takeIf { it.startsWith(DATA_URI_PREFIX) }
    } catch (e: Exception) { Log.w(TAG, "captureScreenshotDataUri", e); null }

    private suspend fun queryUiTree(): String? = try {
        val r = skillRegistry.executeTool(ToolCall(UUID.randomUUID().toString(), "phone_get_ui_tree", JsonObject()))
        if (r.isError) null else r.content
    } catch (e: Exception) { null }
}
