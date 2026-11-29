package com.alipay.pi.a2a.agents

import android.util.Log
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.a2a.A2ALlmCaller
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.a2a.A2ATask
import com.alipay.pi.a2a.A2ATaskHandler
import com.alipay.pi.a2a.A2ATaskResult
import com.alipay.pi.data.repository.TestRepository
import com.google.gson.JsonObject
import java.io.File

/**
 * Logcat analysis specialist: uses its OWN model (per-agent model knob via
 * [A2AAgentCard.modelProfileId] + [A2ALlmCaller]) to analyze logcat files captured
 * during test replay and produce a natural-language summary.
 *
 * Two intents:
 *  - "analyze_logcat": Analyze the logcat for a single report (by reportId) and
 *    return a structured summary covering crashes, ANRs, error patterns, and
 *    health assessment.
 *  - "analyze_logcat_run": Analyze the aggregate logcat for a run (by runId) and
 *    return a run-level summary.
 *
 * The structured [com.alipay.pi.testing.LogcatAnalyzer] data (error/warning counts,
 * crashes, ANRs, top tags) is fed to the LLM as context alongside the raw logcat
 * excerpt (last ~500 lines), so the model can combine precise stats with holistic
 * pattern recognition.
 */
class LogcatAnalyzerAgent(
    private val testRepository: TestRepository,
    private val llmCaller: A2ALlmCaller
) : A2ATaskHandler {

    companion object {
        private const val TAG = "A2A.LogcatAnalyzer"
        private const val MAX_LOGCAT_LINES = 500
        private const val MAX_LINE_LENGTH = 300
    }

    override val agentId = A2ARole.LOGCAT_ANALYZER
    override val card = A2AAgentCard(
        id = A2ARole.LOGCAT_ANALYZER,
        name = "日志分析 Agent",
        role = A2ARole.LOGCAT_ANALYZER,
        description = "基于 LLM 分析测试 logcat 日志，生成崩溃诊断、ANR 分析、高频错误总结和修复建议",
        capabilities = listOf("analyze_logcat", "analyze_logcat_run"),
        // modelProfileId left null → falls back to active profile; UI can bind a dedicated model.
        isLocal = true
    )

    private val systemPrompt = """你是一名 Android 测试日志分析专家。我会给你一段 logcat 日志和结构化的分析数据。
请基于日志内容生成一段简洁的中文总结（200-400字），涵盖以下要点：

1. **整体健康状况**：日志量级、错误/警告占比
2. **关键问题**：崩溃（Crash）、ANR 的具体原因和影响
3. **高频错误**：最频繁出现的错误 Tag 及其可能原因
4. **可疑模式**：是否有异常的重试、资源泄漏、超时等模式
5. **建议**：针对发现的问题给出简要修复建议

注意：
- 只基于日志中实际出现的内容分析，不要臆测
- 如果日志中没有严重问题，明确说明"日志健康，未发现严重问题"
- 使用 Markdown 格式输出"""

    override suspend fun handle(task: A2ATask): A2ATaskResult = when (task.intent) {
        "analyze_logcat" -> analyzeLogcat(task)
        "analyze_logcat_run" -> analyzeLogcatRun(task)
        else -> A2ATaskResult.fail("LogcatAnalyzer: unknown intent '${task.intent}'")
    }

    /**
     * Analyze the logcat for a single report.
     * Payload: { reportId: String }
     */
    private suspend fun analyzeLogcat(task: A2ATask): A2ATaskResult {
        val reportId = task.payload.get("reportId")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
            ?: return A2ATaskResult.fail("analyze_logcat: reportId required")

        val report = testRepository.getReport(reportId)
            ?: return A2ATaskResult.fail("analyze_logcat: report not found: $reportId")

        val logcatPath = report.logcatPath
            ?: return A2ATaskResult.fail("analyze_logcat: report has no logcat data: $reportId")

        val analysis = testRepository.getLogcatAnalysis(reportId)
        val summary = callLlmForSummary(logcatPath, analysis)
            ?: return A2ATaskResult.fail("analyze_logcat: LLM analysis failed for report $reportId")

        val data = JsonObject().apply {
            addProperty("reportId", reportId)
            addProperty("summary", summary)
        }
        return A2ATaskResult.ok("日志分析完成（报告 $reportId）", data)
    }

    /**
     * Analyze the aggregate logcat for a run.
     * Payload: { runId: String }
     */
    private suspend fun analyzeLogcatRun(task: A2ATask): A2ATaskResult {
        val runId = task.payload.get("runId")?.takeIf { it.isJsonPrimitive && !it.isJsonNull }?.asString
            ?: return A2ATaskResult.fail("analyze_logcat_run: runId required")

        val run = testRepository.getRun(runId)
            ?: return A2ATaskResult.fail("analyze_logcat_run: run not found: $runId")

        val logcatPath = run.aggregateLogcatPath
            ?: return A2ATaskResult.fail("analyze_logcat_run: run has no aggregate logcat data: $runId")

        val analysis = run.aggregateLogcat
        val summary = callLlmForSummary(logcatPath, analysis)
            ?: return A2ATaskResult.fail("analyze_logcat_run: LLM analysis failed for run $runId")

        val data = JsonObject().apply {
            addProperty("runId", runId)
            addProperty("summary", summary)
        }
        return A2ATaskResult.ok("运行日志分析完成（运行 $runId）", data)
    }

    /**
     * Call the LLM with the logcat file content + structured analysis as context.
     * Returns the summary text, or null on failure.
     */
    private suspend fun callLlmForSummary(
        logcatPath: String,
        analysis: com.alipay.pi.data.model.LogcatAnalysis?
    ): String? {
        // Read and truncate the logcat file
        val logContent = try {
            val file = File(logcatPath)
            if (!file.exists()) {
                Log.w(TAG, "Logcat file not found: $logcatPath")
                return null
            }
            val lines = file.readLines()
            val start = maxOf(0, lines.size - MAX_LOGCAT_LINES)
            val truncated = lines.subList(start, lines.size)
                .map { it.take(MAX_LINE_LENGTH) }
                .joinToString("\n")
            if (start > 0) {
                "... (省略前 $start 行) ...\n$truncated"
            } else {
                truncated
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read logcat file: $logcatPath", e)
            return null
        }

        // Build the analysis context string
        val analysisContext = if (analysis != null) {
            buildString {
                append("结构化分析数据：\n")
                append("- 总行数: ${analysis.totalLines}\n")
                append("- Verbose: ${analysis.verboseCount}, Debug: ${analysis.debugCount}, ")
                append("Info: ${analysis.infoCount}, Warning: ${analysis.warningCount}, ")
                append("Error: ${analysis.errorCount}, Fatal: ${analysis.fatalCount}\n")
                if (analysis.crashes.isNotEmpty()) {
                    append("- 崩溃(${analysis.crashes.size}):\n")
                    analysis.crashes.take(5).forEach { c ->
                        append("  [${c.timestamp}] ${c.exception}: ${c.message.take(200)}\n")
                    }
                }
                if (analysis.anrs.isNotEmpty()) {
                    append("- ANR(${analysis.anrs.size}):\n")
                    analysis.anrs.take(3).forEach { a -> append("  ${a.take(200)}\n") }
                }
                if (analysis.topErrorTags.isNotEmpty()) {
                    append("- 高频错误 Tag:\n")
                    analysis.topErrorTags.take(5).forEach { t ->
                        append("  ${t.tag} ×${t.count}: ${t.sampleMessage.take(150)}\n")
                    }
                }
                if (analysis.topWarningTags.isNotEmpty()) {
                    append("- 高频警告 Tag:\n")
                    analysis.topWarningTags.take(5).forEach { t ->
                        append("  ${t.tag} ×${t.count}: ${t.sampleMessage.take(150)}\n")
                    }
                }
            }
        } else {
            "结构化分析数据不可用"
        }

        val userPrompt = "$analysisContext\n\n--- 原始日志 ---\n$logContent"
        val prompt = llmCaller.resolvePrompt(card, systemPrompt)
        return llmCaller.complete(card, prompt, userPrompt)
    }
}