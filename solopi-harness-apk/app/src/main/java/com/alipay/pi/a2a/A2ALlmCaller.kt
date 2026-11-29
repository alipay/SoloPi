package com.alipay.pi.a2a

import android.util.Log
import com.alipay.pi.agent.collectTextReply
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.ModelConfig
import com.alipay.pi.data.model.ModelProfile
import com.alipay.pi.data.repository.ChatRepository
import com.alipay.pi.data.repository.ConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single-shot LLM caller used by specialist agents (Dispatcher / Corrector / Assertor) to run
 * reasoning with THEIR OWN model + identity, independent of the active conversation's model.
 *
 * This is the per-agent model knob made real: callers pass an [A2AAgentCard]; A2ALlmCaller
 * resolves its [ModelProfile] (card.modelProfileId → that profile, else the globally-active one),
 * builds a system+user message pair, and drains `ChatRepository.streamChatWithTools` (with no
 * tools — specialists reason over the prompt and return structured/text output) into a String.
 *
 * Executor and Performance agents don't need this — they drive deterministic phone/perf tools, no
 * LLM. Only the reasoning specialists (Dispatcher plan/summary, Corrector fix proposal, Assertor
 * screenshot judge already has ScreenshotJudge) call here.
 */
@Singleton
class A2ALlmCaller @Inject constructor(
    private val chatRepository: ChatRepository,
    private val configRepository: ConfigRepository,
    private val configStore: A2AAgentConfigStore
) {
    companion object {
        private const val TAG = "A2ALlmCaller"
    }

    /**
     * The effective card for [card]'s agent: built-in card merged with this agent's persisted user
     * overrides. Specialists always run with THIS card's modelProfileId/systemPrompt — that's what
     * makes each agent independently configurable. Exposed so the config UI can show effective state.
     */
    suspend fun effectiveCard(card: A2AAgentCard): A2AAgentCard =
        configStore.applyOverrides(card, configStore.get(card.id))

    /**
     * Run one LLM completion with the agent's resolved model + [systemPrompt] + [userPrompt].
     * [systemPrompt] is the caller's prompt (e.g. Corrector's fix prompt); if the user has pinned a
     * custom identity in [A2AAgentConfigStore], that custom prompt is NOT auto-injected here —
     * callers already pass their specialized prompt. The override that applies here is the MODEL:
     * the effective modelProfileId wins over the built-in card's. Returns the assistant's text, or
     * null on any failure (specialists degrade to deterministic fallback rather than crash the run).
     */
    suspend fun complete(card: A2AAgentCard, systemPrompt: String, userPrompt: String): String? {
        val effective = effectiveCard(card)
        val config = resolveModelConfig(effective) ?: run {
            Log.w(TAG, "${effective.id}: no model resolved, skipping LLM call")
            return null
        }
        val messages = listOf(
            ChatMessage(role = "system", content = systemPrompt),
            ChatMessage(role = "user", content = userPrompt)
        )
        return try {
            val out = collectTextReply(
                chatRepository.streamChatWithTools(config, messages, null, strict = true),
                maxChars = 65_536
            )
            Log.i(TAG, "Specialist model reply completed (${out.length} chars)")
            out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Specialist model call failed", e)
            null
        }
    }

    /**
     * Resolve the system prompt to use for [card]'s agent: the user-pinned identity override if one
     * exists, else [defaultPrompt]. This is the "独立配置身份" knob — a specialist's hard-coded
     * prompt is only a fallback; a custom prompt from the config UI takes precedence.
     */
    suspend fun resolvePrompt(card: A2AAgentCard, defaultPrompt: String): String {
        val effective = effectiveCard(card)
        return effective.systemPrompt?.takeIf { it.isNotBlank() } ?: defaultPrompt
    }

    /** Resolve this agent's ModelConfig: its dedicated profile, else the active profile, else null. */
    private suspend fun resolveModelConfig(card: A2AAgentCard): ModelConfig? {
        val profileId = card.modelProfileId
        if (!profileId.isNullOrBlank()) {
            val profiles = configRepository.profilesFlow.first()
            profiles.firstOrNull { it.id == profileId }?.let { return it.toModelConfig() }
            Log.w(TAG, "agent ${card.id} modelProfileId=$profileId not found, falling back to active")
        }
        return configRepository.activeProfileFlow.first()?.toModelConfig()
    }
}
