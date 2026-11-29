package com.alipay.pi.a2a

import com.google.gson.JsonObject
import java.util.UUID

/**
 * A2A (Agent-to-Agent) protocol models. Simplified from the A2A specification: JSON-RPC 2.0 over
 * HTTP for remote agents, direct coroutine calls for local (in-process) agents.
 *
 * Lifecycle of a task:
 *   submitted → working → (completed | failed | input-required) → canceled
 *
 * Local handlers resolve synchronously inside [A2ARegistry.sendTask] — the task is returned in a
 * terminal state. Remote handlers go through [A2AHttpClient] (M10) with task/send → poll/get or
 * stream. The wire shape is identical so local and remote agents are interchangeable to callers.
 */

/** Roles for the 6 specialist agents in the test-orchestration topology. */
object A2ARole {
    const val DISPATCHER = "dispatcher"       // task 分发 / 汇总
    const val EXECUTOR = "executor"           // 执行用例步骤
    const val PERFORMANCE = "performance"     // 采集性能
    const val ASSERTOR = "assertor"           // 断言判定
    const val CORRECTOR = "corrector"         // 用例修正
    const val LOGCAT_ANALYZER = "logcat_analyzer" // 日志分析
    const val ORCHESTRATOR = "orchestrator"   // (远端) 电脑 Agent
    /** Built-in local role ids. */
    val LOCAL_ROLES = setOf(DISPATCHER, EXECUTOR, PERFORMANCE, ASSERTOR, CORRECTOR, LOGCAT_ANALYZER)
    /** Remote (desktop/external) role ids. */
    val REMOTE_ROLES = setOf(ORCHESTRATOR)
}

/** Task lifecycle states. Matches A2A spec states (lowercased). */
object A2ATaskStatus {
    const val SUBMITTED = "submitted"
    const val WORKING = "working"
    const val INPUT_REQUIRED = "input-required"
    const val COMPLETED = "completed"
    const val FAILED = "failed"
    const val CANCELED = "canceled"
    fun isTerminal(s: String) = s in setOf(COMPLETED, FAILED, CANCELED)
}

/**
 * Agent identity + capability card. Mirrors the A2A AgentCard so local specialists and remote
 * agents describe themselves uniformly.
 *
 * @param id Stable agent id (e.g. "dispatcher", "remote-pc-log").
 * @param role One of [A2ARole] for built-ins, or "remote" for external agents.
 * @param capabilities Tool/skill names this agent can serve. Callers use these to pick a receiver
 *   for a given intent (e.g. an intent needing "perf_collect" targets the performance agent).
 * @param modelProfileId The [com.alipay.pi.data.model.ModelProfile] id this agent uses for its LLM
 *   calls. null = fall back to the globally-active profile. This is the per-agent model knob.
 * @param systemPrompt The agent's identity prompt. null = derive from a default role prompt.
 * @param endpoint Remote HTTP endpoint (Agent Card / JSON-RPC base URL). null = local in-process.
 * @param isLocal True for in-process specialists; false for remote (network) agents.
 */
data class A2AAgentCard(
    val id: String,
    val name: String,
    val description: String = "",
    val role: String,
    val capabilities: List<String> = emptyList(),
    val modelProfileId: String? = null,
    val systemPrompt: String? = null,
    val endpoint: String? = null,
    val isLocal: Boolean = true
) {
    fun supports(capability: String): Boolean = capability in capabilities
}

/**
 * A unit of work sent from one agent to another. payload is a free-form JSON object (intent-
 * specific: e.g. {caseId, steps, failReason} for a corrector task, {reportId} for a perf task).
 */
data class A2ATask(
    val id: String = UUID.randomUUID().toString(),
    val senderId: String,
    val receiverId: String,
    val intent: String,
    val payload: JsonObject = JsonObject(),
    val status: String = A2ATaskStatus.SUBMITTED,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun withStatus(s: String): A2ATask = copy(status = s, updatedAt = System.currentTimeMillis())
}

/**
 * Result of handling a task. For local agents this is what [A2ATaskHandler.handle] returns; for
 * remote agents it's reconstructed from the JSON-RPC response.
 *
 * @param success True if the task reached [A2ATaskStatus.COMPLETED] with a usable result.
 * @param content Human-readable outcome / summary (shown in logs / reports).
 * @param data Structured result payload (intent-specific).
 * @param error Failure message when [success] is false.
 */
data class A2ATaskResult(
    val success: Boolean,
    val content: String = "",
    val data: JsonObject = JsonObject(),
    val error: String? = null
) {
    companion object {
        fun ok(content: String, data: JsonObject = JsonObject()) = A2ATaskResult(true, content, data)
        fun fail(error: String, data: JsonObject = JsonObject()) = A2ATaskResult(false, "", data, error)
    }
}

/**
 * Implemented by local (in-process) specialist agents. [handle] runs on a background dispatcher and
 * resolves to a terminal [A2ATaskResult]. Remote agents are NOT handlers — they're reached via the
 * [A2AHttpClient] through [A2ARegistry].
 */
interface A2ATaskHandler {
    val agentId: String
    val card: A2AAgentCard
    suspend fun handle(task: A2ATask): A2ATaskResult
}
