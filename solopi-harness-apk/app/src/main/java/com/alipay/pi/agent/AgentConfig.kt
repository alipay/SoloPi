package com.alipay.pi.agent

/**
 * Config for a chat-facing agent (hardcoded presets live in [com.alipay.pi.agent.AgentRegistry]).
 *
 * @param modelProfileId Optional dedicated [com.alipay.pi.data.model.ModelProfile] id. When set,
 *   this agent's LLM calls use that profile instead of the globally-active one (per-agent model
 *   knob for the A2A specialist topology — dispatcher/corrector/assertor can each pick a model).
 *   null/blank = fall back to the active profile.
 */
data class AgentConfig(
    val id: String,
    val name: String,
    val systemPrompt: String,
    val model: String = "qwen-plus",
    val skills: List<String> = emptyList(),
    val enabled: Boolean = true,
    val modelProfileId: String? = null
)
