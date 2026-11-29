package com.alipay.pi.a2a.agents

import android.util.Log
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.a2a.A2ALlmCaller
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.a2a.A2ATask
import com.alipay.pi.a2a.A2ATaskHandler
import com.alipay.pi.a2a.A2ATaskResult
import com.alipay.pi.data.model.TestAssertion
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Corrector specialist: proposes fixes for failed test steps using its OWN model (per-agent model
 * knob — [A2AAgentCard.modelProfileId] via [A2ALlmCaller]).
 *
 * Two intents:
 *  - "suggest_fix": Returns a diagnostic + suggestion for human review (no auto-apply).
 *  - "auto_fix": Attempts to find a matching historical case. If a high-confidence fix is found,
 *    auto-applies it via [TestRepository.updateCase]. Falls back to suggest_fix otherwise.
 */
class CorrectorAgent(
    private val testRepository: TestRepository,
    private val llmCaller: A2ALlmCaller
) : A2ATaskHandler {

    companion object { private const val TAG = "A2A.Corrector" }

    override val agentId = A2ARole.CORRECTOR
    override val card = A2AAgentCard(
        id = A2ARole.CORRECTOR, name = "用例修正 Agent", role = A2ARole.CORRECTOR,
        description = "分析失败步骤并提出修正建议，支持自动修正历史用例",
        capabilities = listOf("suggest_fix", "auto_fix"),
        // modelProfileId left null → falls back to active profile; UI can bind a dedicated model.
        isLocal = true
    )

    private val systemPrompt = """你是 Android UI 测试用例修正专家。用户会给你一个失败的测试步骤及其上下文，请你诊断失败原因并提出修正建议。
必须**只**回复一个 JSON 对象，不要任何额外文字：
{"diagnosis":"中文诊断失败原因","suggestedFix":"中文描述建议如何修正步骤（改参数/加等待/换定位/加断言等）","confidence":"high|medium|low"}
基于手机自动化常识判断：常见失败原因包括元素未加载完（需加等待）、定位不准（换 text/resourceId）、动画遮挡（加大 retry）、套餐/弹窗干扰等。不要臆测截图内容。"""

    private val autoFixSystemPrompt = """你是 Android UI 测试用例自动修正专家。你会收到一个失败的测试步骤，以及一个历史用例中对应的参考步骤。

如果历史步骤能帮助你修正失败步骤，请输出一个可直接替换的完整步骤 JSON：
{"correctedStep":{"toolName":"...","arguments":{...},"assertion":{"type":"...","params":{...}},"expected":"..."},"rationale":"修正理由","confidence":"high|medium|low"}

当 confidence 为 "high" 时，系统会自动应用修正。其他情况仅提供建议。
如果历史步骤无法帮助修正，confidence 设为 "low"。"""

    override suspend fun handle(task: A2ATask): A2ATaskResult = when (task.intent) {
        "suggest_fix" -> suggestFix(task)
        "auto_fix" -> autoFix(task)
        else -> A2ATaskResult.fail("Corrector: unknown intent '${task.intent}'")
    }

    private suspend fun suggestFix(task: A2ATask): A2ATaskResult {
        val rawCaseId = task.payload.get("caseId")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString.orEmpty()
        // Resolve caseId: explicit, else from the reportId the Dispatcher passes (caseId is blank
        // at the orchestration level — recover it from the failing report).
        var caseId = rawCaseId
        if (caseId.isBlank()) {
            val reportId = task.payload.get("reportId")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
            caseId = reportId?.let { testRepository.getReport(it)?.caseId }.orEmpty()
        }
        if (caseId.isBlank()) return A2ATaskResult.fail("suggest_fix: caseId required (could not resolve from reportId)")
        val error = task.payload.get("error")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString ?: "未知错误"
        val failedTool = task.payload.get("toolName")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString ?: ""
        val steps = testRepository.getSteps(caseId)
        if (steps.isEmpty()) return A2ATaskResult.fail("suggest_fix: case has no steps")

        val idx = task.payload.get("failedStepIndex")?.asInt?.let { if (it in steps.indices) it else null }
            ?: steps.indexOfLast { it.toolName == failedTool }.takeIf { it >= 0 } ?: 0
        val stepCtx = buildContext(steps, idx)

        val userPrompt = """失败用例 ID: $caseId
失败步骤 #${idx + 1}: ${steps[idx].toolName}
失败步骤参数: ${steps[idx].arguments}
失败错误: $error

前后步骤上下文:
$stepCtx

请诊断失败原因并提修正建议。"""
        val prompt = llmCaller.resolvePrompt(card, systemPrompt)
        val raw = llmCaller.complete(card, prompt, userPrompt)
            ?: return A2ATaskResult(
                success = false, content = "修正建议生成失败（模型未响应）",
                data = JsonObject().apply { addProperty("caseId", caseId); addProperty("failedStepIndex", idx) }
            )
        val data = JsonObject().apply {
            addProperty("caseId", caseId)
            addProperty("failedStepIndex", idx)
            addProperty("toolName", steps[idx].toolName)
            addProperty("rawSuggestion", raw)
            // Best-effort: surface the model's JSON if it produced one.
            add("parsed", parseFixJson(raw))
        }
        return A2ATaskResult.ok("已生成修正建议（步骤#${idx + 1} ${steps[idx].toolName}）", data)
    }

    /**
     * Auto-fix: try to find a matching historical case, then ask the LLM to produce a
     * corrected step. If confidence is "high", auto-apply the fix via [TestRepository.updateCase].
     * Also supports searching by goal text when caseId is from an ephemeral/unsaved case.
     */
    private suspend fun autoFix(task: A2ATask): A2ATaskResult {
        val rawCaseId = task.payload.get("caseId")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString.orEmpty()
        var caseId = rawCaseId
        if (caseId.isBlank()) {
            val reportId = task.payload.get("reportId")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
            caseId = reportId?.let { testRepository.getReport(it)?.caseId }.orEmpty()
        }
        val goal = task.payload.get("goal")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString.orEmpty()
        if (caseId.isBlank()) return A2ATaskResult.fail("auto_fix: caseId required")
        val error = task.payload.get("error")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString ?: "未知错误"
        val steps = testRepository.getSteps(caseId)
        if (steps.isEmpty()) return A2ATaskResult.fail("auto_fix: case has no steps")

        val failedTool = task.payload.get("toolName")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString ?: ""
        val idx = task.payload.get("failedStepIndex")?.asInt?.let { if (it in steps.indices) it else null }
            ?: steps.indexOfLast { it.toolName == failedTool }.takeIf { it >= 0 } ?: 0
        val stepCtx = buildContext(steps, idx)

        // Search for a similar historical case (hybrid: simple + LLM semantic matching)
        var matchingCaseId = findSimilarHistoricalCase(caseId, steps, idx)

        // If no match found and we have a goal, try goal-based search
        if (matchingCaseId == null && goal.isNotBlank()) {
            matchingCaseId = findHistoricalCaseByGoal(goal, caseId)
        }

        if (matchingCaseId == null) {
            Log.i(TAG, "auto_fix: no similar historical case found, falling back to suggest_fix")
            return suggestFix(task)
        }

        // Read the historical case's steps
        val histSteps = testRepository.getSteps(matchingCaseId)
        val histCtx = if (histSteps.isNotEmpty()) {
            histSteps.take(5).mapIndexed { i, s -> "#${i + 1} ${s.toolName} ${s.arguments}" }.joinToString("\n")
        } else "（无步骤）"

        // Ask the LLM to compare and produce a corrected step
        val userPrompt = """失败用例 ID: $caseId
失败步骤 #${idx + 1}: ${steps[idx].toolName}
失败步骤参数: ${steps[idx].arguments}
失败错误: $error
${if (goal.isNotBlank()) "原始测试目标: $goal" else ""}

前后步骤上下文:
$stepCtx

历史相似用例 ID: $matchingCaseId
历史用例步骤:
$histCtx

请参考历史用例，输出可直接替换的 correctedStep。"""

        val prompt = llmCaller.resolvePrompt(card, autoFixSystemPrompt)
        val raw = llmCaller.complete(card, prompt, userPrompt)
            ?: return A2ATaskResult(
                success = false, content = "自动修正生成失败（模型未响应）",
                data = JsonObject().apply { addProperty("caseId", caseId); addProperty("failedStepIndex", idx); addProperty("autoApplied", false) }
            )

        // Parse the LLM response
        val parsed = parseAutoFixJson(raw)
        val confidence = parsed?.get("confidence")?.asString ?: "low"

        val data = JsonObject().apply {
            addProperty("caseId", caseId)
            addProperty("failedStepIndex", idx)
            addProperty("toolName", steps[idx].toolName)
            addProperty("matchingCaseId", matchingCaseId)
            addProperty("autoApplied", false)
            addProperty("rawSuggestion", raw)
            add("parsed", parsed)
        }

        if (confidence == "high" && parsed != null) {
            // Auto-apply: replace the failed step with the corrected step
            val correctedStepJson = parsed.getAsJsonObject("correctedStep")
            if (correctedStepJson != null) {
                val correctedStep = parseCorrectedStep(correctedStepJson, steps[idx])
                val correctedSteps = steps.toMutableList()
                correctedSteps[idx] = correctedStep
                testRepository.updateCase(caseId, steps = correctedSteps)
                data.addProperty("autoApplied", true)
                Log.i(TAG, "auto_fix: auto-applied corrected step for caseId=$caseId idx=$idx")
            }
        }

        val summary = if (data.get("autoApplied")?.asBoolean == true) {
            "已自动修正步骤#${idx + 1}（来自历史用例 $matchingCaseId）"
        } else {
            "修正建议已生成（步骤#${idx + 1}，置信度=$confidence）"
        }
        return A2ATaskResult.ok(summary, data)
    }

    /**
     * Find a historical case by goal/intent text matching.
     * Used when step-based matching fails but we have the original test goal.
     */
    private suspend fun findHistoricalCaseByGoal(goal: String, excludeCaseId: String): String? {
        val allCases = testRepository.getAllCases().filter { it.id != excludeCaseId }
        if (allCases.isEmpty()) return null

        // Simple keyword overlap on intent/name
        val goalWords = goal.split(Regex("\\s+")).filter { it.length >= 2 }.toSet()
        var bestMatch: String? = null
        var bestScore = 0

        for (c in allCases) {
            val caseText = "${c.name} ${c.intent}"
            val caseWords = caseText.split(Regex("\\s+")).filter { it.length >= 2 }.toSet()
            val overlap = goalWords.intersect(caseWords).size
            val contains = goalWords.count { caseText.contains(it) }
            val score = overlap * 2 + contains
            if (score > bestScore) {
                bestScore = score
                bestMatch = c.id
            }
        }

        return if (bestScore >= 2) bestMatch else null
    }

    /**
     * Find a historical case similar to the current failing case.
     * Uses a hybrid approach: first simple text/tool matching, then LLM-based
     * semantic matching if the simple approach doesn't find a high-confidence match.
     */
    private suspend fun findSimilarHistoricalCase(
        currentCaseId: String,
        currentSteps: List<TestStep>,
        failedStepIndex: Int
    ): String? {
        val currentCase = testRepository.getCase(currentCaseId) ?: return null
        val allCases = testRepository.getAllCases().filter { it.id != currentCaseId }
        if (allCases.isEmpty()) return null

        // Phase 1: Simple matching — look for cases with overlapping tool names
        val currentToolSeq = currentSteps.map { it.toolName }
        val failedTool = if (failedStepIndex in currentSteps.indices) currentSteps[failedStepIndex].toolName else ""

        var bestMatch: String? = null
        var bestScore = 0

        for (c in allCases) {
            val cSteps = testRepository.getSteps(c.id)
            val cToolSeq = cSteps.map { it.toolName }
            // Score: number of shared tools in sequence + bonus for same failed tool
            val sharedCount = currentToolSeq.intersect(cToolSeq.toSet()).size
            val hasFailedTool = cToolSeq.contains(failedTool)
            val score = sharedCount + (if (hasFailedTool) 2 else 0) +
                (if (c.intent.isNotBlank() && currentCase.intent.isNotBlank() && c.intent.contains(currentCase.intent.take(10))) 3 else 0)
            if (score > bestScore) {
                bestScore = score
                bestMatch = c.id
            }
        }

        // High-confidence simple match (≥2 shared tools + same failed tool)
        if (bestScore >= 4 && bestMatch != null) {
            Log.i(TAG, "findSimilarHistoricalCase: simple match found (score=$bestScore) id=$bestMatch")
            return bestMatch
        }

        // Phase 2: LLM-based semantic matching for harder cases
        // Only attempt if there are candidate cases and the simple score is borderline (2-3)
        if (bestScore >= 2 && bestMatch != null) {
            val llmMatch = llmSemanticMatch(currentCase, currentSteps, failedStepIndex, bestMatch, allCases)
            if (llmMatch != null) {
                Log.i(TAG, "findSimilarHistoricalCase: LLM semantic match found id=$llmMatch")
                return llmMatch
            }
            // Fall back to the simple match if LLM doesn't improve
            return bestMatch
        }

        // Only return a match if the score is meaningful (at least 2 shared tools)
        return if (bestScore >= 2) bestMatch else null
    }

    /**
     * Use LLM to semantically match the failing case against historical cases.
     * Returns the best-matching case ID, or null if the LLM doesn't find a good match.
     */
    private suspend fun llmSemanticMatch(
        currentCase: com.alipay.pi.data.db.TestCaseEntity,
        currentSteps: List<TestStep>,
        failedStepIndex: Int,
        simpleMatchId: String,
        allCases: List<com.alipay.pi.data.db.TestCaseEntity>
    ): String? {
        val failedStep = if (failedStepIndex in currentSteps.indices) currentSteps[failedStepIndex] else null
        val candidates = allCases.take(5).map { c ->
            val steps = testRepository.getSteps(c.id).take(3).mapIndexed { i, s ->
                "#${i + 1} ${s.toolName} ${s.arguments}"
            }.joinToString("; ")
            "用例ID=${c.id} 名称=${c.name} 意图=${c.intent} 步骤=$steps"
        }.joinToString("\n")

        val userPrompt = """当前失败用例：
名称: ${currentCase.name}
意图: ${currentCase.intent}
失败步骤: ${failedStep?.toolName ?: "unknown"} ${failedStep?.arguments ?: ""}

候选历史用例：
$candidates

请判断哪个历史用例与当前失败用例最相似（语义匹配），可以用于修正。
只回复 JSON：{"matchId":"最佳匹配的用例ID","confidence":"high|medium|low","reason":"匹配原因"}
如果都不匹配，confidence 设为 low。"""

        val prompt = llmCaller.resolvePrompt(card, """你是测试用例相似度匹配专家。判断历史用例是否与当前失败用例语义相似，可用于自动修正。
只回复 JSON，不要额外文字：{"matchId":"id","confidence":"high|medium|low","reason":"原因"}""")
        val raw = llmCaller.complete(card, prompt, userPrompt) ?: return null
        return try {
            val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
            if (start !in 0..end) return null
            val obj = JsonParser.parseString(raw.substring(start, end + 1)).asJsonObject
            val matchId = obj.get("matchId")?.asString
            val confidence = obj.get("confidence")?.asString ?: "low"
            if (confidence in listOf("high", "medium") && matchId != null) matchId else null
        } catch (e: Exception) {
            Log.w(TAG, "llmSemanticMatch parse failed", e)
            null
        }
    }

    /** Parse the auto_fix LLM response JSON. */
    private fun parseAutoFixJson(raw: String): JsonObject? = try {
        val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
        if (start in 0..end) JsonParser.parseString(raw.substring(start, end + 1)).asJsonObject
        else null
    } catch (e: Exception) { Log.w(TAG, "parseAutoFixJson", e); null }

    /** Convert the LLM's correctedStep JSON to a [TestStep], defaulting to the original step's values. */
    private fun parseCorrectedStep(obj: JsonObject, originalStep: TestStep): TestStep {
        val toolName = obj.get("toolName")?.asString ?: originalStep.toolName
        val arguments = obj.getAsJsonObject("arguments")?.let { argsObj ->
            val map = mutableMapOf<String, Any?>()
            for ((key, value) in argsObj.entrySet()) {
                map[key] = jsonElementToValue(value)
            }
            map
        } ?: originalStep.arguments
        val assertionObj = obj.getAsJsonObject("assertion")
        val assertion: TestAssertion? = if (assertionObj != null) {
            val rawType = assertionObj.get("type")?.asString.orEmpty()
            val type = rawType.ifBlank { originalStep.assertion?.type }
            if (type.isNullOrBlank()) {
                originalStep.assertion
            } else {
                val params = mutableMapOf<String, Any?>()
                val paramsObj = assertionObj.getAsJsonObject("params")
                if (paramsObj != null) {
                    for ((key, value) in paramsObj.entrySet()) {
                        params[key] = jsonElementToValue(value)
                    }
                }
                TestAssertion(type = type, params = params)
            }
        } else originalStep.assertion
        val expected = obj.get("expected")?.asString ?: originalStep.expected

        return originalStep.copy(
            toolName = toolName,
            arguments = arguments,
            assertion = assertion,
            expected = expected
        )
    }

    /** Render a few neighboring steps as a compact context block for the LLM. */
    private fun buildContext(steps: List<TestStep>, idx: Int): String {
        val from = (idx - 1).coerceAtLeast(0)
        val to = (idx + 1).coerceAtMost(steps.lastIndex)
        return (from..to).joinToString("\n") { i ->
            val mark = if (i == idx) " ← 失败" else ""
            "#${i + 1} ${steps[i].toolName} ${steps[i].arguments}$mark"
        }
    }

    /** Convert a Gson JsonElement to a Kotlin value for TestStep.arguments / TestAssertion.params. */
    private fun jsonElementToValue(value: JsonElement): Any? {
        return when {
            value.isJsonNull -> null
            value.isJsonPrimitive -> {
                val prim = value.asJsonPrimitive
                when {
                    prim.isBoolean -> prim.asBoolean
                    prim.isNumber -> prim.asNumber
                    prim.isString -> prim.asString
                    else -> value.toString()
                }
            }
            else -> value.toString()
        }
    }

    private fun parseFixJson(raw: String): JsonObject = try {
        val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
        if (start in 0..end) com.google.gson.JsonParser.parseString(raw.substring(start, end + 1)).asJsonObject
        else JsonObject().apply { addProperty("text", raw) }
    } catch (e: Exception) { Log.w(TAG, "parseFixJson", e); JsonObject().apply { addProperty("text", raw) } }
}
