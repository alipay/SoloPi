package com.alipay.pi.data.repository

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.alipay.pi.data.model.AgentConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.agentConfigDataStore: DataStore<Preferences> by preferencesDataStore(name = "agent_config")

/**
 * Repository for managing Agent configurations (AGENTS/SOUL/PROFILE).
 * Persisted via DataStore with Gson serialization.
 */
@Singleton
class AgentConfigRepository @Inject constructor(
    private val context: Context,
    private val gson: Gson
) {
    companion object {
        private const val TAG = "AgentConfigRepo"
        private val KEY_AGENTS = stringPreferencesKey("agent_configs")
        private val KEY_ACTIVE_AGENT_ID = stringPreferencesKey("active_agent_id")
        /** Bump when built-in agent prompts (AGENTS.md) are updated so existing users get the new content. */
        private const val AGENT_SCHEMA_VERSION = 2
        private val KEY_AGENT_SCHEMA_VERSION = intPreferencesKey("agent_schema_version")
    }

    private val listType = object : TypeToken<List<AgentConfig>>() {}.type

    /**
     * Observe all agent configurations.
     */
    val agentsFlow: Flow<List<AgentConfig>> = context.agentConfigDataStore.data.map { prefs ->
        val json = prefs[KEY_AGENTS]
        if (json.isNullOrBlank()) {
            emptyList()
        } else {
            try {
                gson.fromJson<List<AgentConfig>>(json, listType) ?: emptyList()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse agent configs", e)
                emptyList()
            }
        }
    }

    /**
     * Observe the currently active agent configuration.
     */
    val activeAgentFlow: Flow<AgentConfig?> = context.agentConfigDataStore.data.map { prefs ->
        val activeId = prefs[KEY_ACTIVE_AGENT_ID]
        if (activeId.isNullOrBlank()) {
            null
        } else {
            try {
                val json = prefs[KEY_AGENTS]
                if (json.isNullOrBlank()) {
                    null
                } else {
                    val agents = gson.fromJson<List<AgentConfig>>(json, listType) ?: emptyList()
                    agents.find { it.id == activeId }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to find active agent", e)
                null
            }
        }
    }

    /**
     * Get the active agent's system prompt (concatenation of AGENTS + SOUL + PROFILE).
     * Returns null if no active agent is set.
     */
    val activeSystemPromptFlow: Flow<String?> = activeAgentFlow.map { agent ->
        agent?.toSystemPrompt()
    }

    /**
     * Set the active agent by ID.
     */
    suspend fun setActiveAgentId(id: String) {
        context.agentConfigDataStore.edit { prefs ->
            prefs[KEY_ACTIVE_AGENT_ID] = id
        }
    }

    /**
     * Add a new agent configuration.
     * If it's the first one, set it as active automatically.
     */
    suspend fun addAgent(agent: AgentConfig): AgentConfig {
        val agents = agentsFlow.first().toMutableList()
        val isFirst = agents.isEmpty()
        val newAgent = if (isFirst) {
            agent.copy(isActive = true)
        } else {
            agent
        }
        agents.add(newAgent)
        context.agentConfigDataStore.edit { prefs ->
            prefs[KEY_AGENTS] = gson.toJson(agents)
            if (isFirst) {
                prefs[KEY_ACTIVE_AGENT_ID] = newAgent.id
            }
        }
        return newAgent
    }

    /** Atomically create a dedicated reply agent or return an identical existing configuration. */
    suspend fun createReplyAgent(name: String, instructions: String): AgentConfig {
        var result: AgentConfig? = null
        context.agentConfigDataStore.edit { prefs ->
            val json = prefs[KEY_AGENTS]
            val agents: List<AgentConfig> = if (json.isNullOrBlank()) emptyList() else
                requireNotNull(gson.fromJson<List<AgentConfig>>(json, listType)) { "Agent configuration is invalid" }
            when (val decision = decideReplyAgent(agents, name, instructions)) {
                is ReplyAgentDecision.Existing -> result = decision.agent
                ReplyAgentDecision.Conflict -> error("An agent with this name already exists with different settings")
                ReplyAgentDecision.Create -> {
                    val agent = AgentConfig(name = name, description = REPLY_AGENT_DESCRIPTION,
                        agentsMd = instructions, soulMd = "", profileMd = "", isActive = false)
                    prefs[KEY_AGENTS] = gson.toJson(agents + agent)
                    result = agent
                }
            }
        }
        return checkNotNull(result)
    }

    /**
     * Update an existing agent configuration.
     */
    suspend fun updateAgent(agent: AgentConfig) {
        val agents = agentsFlow.first().toMutableList()
        val index = agents.indexOfFirst { it.id == agent.id }
        if (index >= 0) {
            val updated = agent.copy(updatedAt = System.currentTimeMillis())
            agents[index] = updated
            context.agentConfigDataStore.edit { prefs ->
                prefs[KEY_AGENTS] = gson.toJson(agents)
            }
        }
    }

    /**
     * Delete an agent configuration.
     * If deleting the active agent, switch to the first remaining one.
     */
    suspend fun deleteAgent(id: String) {
        val agents = agentsFlow.first().toMutableList()
        if (agents.size <= 1) return // Keep at least one agent

        val toDelete = agents.find { it.id == id } ?: return
        agents.remove(toDelete)

        context.agentConfigDataStore.edit { prefs ->
            prefs[KEY_AGENTS] = gson.toJson(agents)
            val currentActiveId = prefs[KEY_ACTIVE_AGENT_ID]
            if (currentActiveId == id) {
                val newActive = agents.firstOrNull()
                prefs[KEY_ACTIVE_AGENT_ID] = newActive?.id ?: ""
            }
        }
    }

    /**
     * Ensure default agents exist on fresh installs.
     * Should be called once at app startup.
     *
     * Built-in presets: SoloPi (通用助手), Coder (代码工匠), Pilot (飞手).
     *
     * Also updates existing built-in agents' AGENTS.md when [AGENT_SCHEMA_VERSION] is bumped,
     * so prompt improvements (like A2A collaboration guidance) reach users who already have
     * DataStore data from a previous version.
     */
    suspend fun ensureDefaultAgent() {
        context.agentConfigDataStore.edit { prefs ->
            val existingJson = prefs[KEY_AGENTS]

            if (existingJson.isNullOrBlank()) {
                // Fresh install: create defaults
                val solopi = AgentConfig(
                    name = "SoloPi",
                    description = "默认 AI 助手",
                    agentsMd = AgentConfig.DEFAULT_AGENTS_MD,
                    soulMd = AgentConfig.DEFAULT_SOUL_MD,
                    profileMd = AgentConfig.DEFAULT_PROFILE_MD,
                    isActive = false
                )
                val coder = AgentConfig(
                    name = "代码工匠",
                    description = "编程与架构专家，擅长代码编写、调试、架构设计",
                    agentsMd = AgentConfig.CODER_AGENTS_MD,
                    soulMd = AgentConfig.CODER_SOUL_MD,
                    profileMd = AgentConfig.CODER_PROFILE_MD,
                    isActive = false
                )
                val pilot = AgentConfig(
                    name = "飞手",
                    description = "UI 自动化测试执行，擅长在设备上操控 App 并验证流程",
                    agentsMd = AgentConfig.QA_PILOT_AGENTS_MD,
                    soulMd = AgentConfig.QA_PILOT_SOUL_MD,
                    profileMd = AgentConfig.QA_PILOT_PROFILE_MD,
                    isActive = true
                )
                val defaults = listOf(solopi, coder, pilot)
                prefs[KEY_AGENTS] = gson.toJson(defaults)
                prefs[KEY_ACTIVE_AGENT_ID] = pilot.id
                prefs[KEY_AGENT_SCHEMA_VERSION] = AGENT_SCHEMA_VERSION
                Log.d(TAG, "Created default agents: ${defaults.map { it.name }}")
                return@edit
            }

            // Upgrade path: if schema version is older, refresh built-in agents' prompts
            val storedVersion = prefs[KEY_AGENT_SCHEMA_VERSION] ?: 0
            if (storedVersion < AGENT_SCHEMA_VERSION) {
                try {
                    val agents = gson.fromJson<List<AgentConfig>>(existingJson, listType).toMutableList()
                    var updated = false
                    for (i in agents.indices) {
                        val a = agents[i]
                        when (a.name) {
                            "SoloPi" -> {
                                agents[i] = a.copy(agentsMd = AgentConfig.DEFAULT_AGENTS_MD)
                                updated = true
                            }
                            "代码工匠" -> {
                                agents[i] = a.copy(agentsMd = AgentConfig.CODER_AGENTS_MD)
                                updated = true
                            }
                            "飞手" -> {
                                agents[i] = a.copy(agentsMd = AgentConfig.QA_PILOT_AGENTS_MD)
                                updated = true
                            }
                        }
                    }
                    if (updated) {
                        prefs[KEY_AGENTS] = gson.toJson(agents)
                        Log.i(TAG, "Upgraded agent prompts to schema v$AGENT_SCHEMA_VERSION")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to upgrade agent prompts", e)
                }
                prefs[KEY_AGENT_SCHEMA_VERSION] = AGENT_SCHEMA_VERSION
            }
        }
    }
}

internal const val REPLY_AGENT_DESCRIPTION = "微信文本回复专用 Agent"

internal sealed class ReplyAgentDecision {
    data object Create : ReplyAgentDecision()
    data object Conflict : ReplyAgentDecision()
    data class Existing(val agent: AgentConfig) : ReplyAgentDecision()
}

internal fun decideReplyAgent(agents: List<AgentConfig>, name: String, instructions: String): ReplyAgentDecision {
    val matches = agents.filter { it.name.trim() == name }
    if (matches.isEmpty()) return ReplyAgentDecision.Create
    val agent = matches.singleOrNull() ?: return ReplyAgentDecision.Conflict
    return if (agent.description == REPLY_AGENT_DESCRIPTION && agent.agentsMd == instructions &&
        agent.soulMd.isBlank() && agent.profileMd.isBlank()) ReplyAgentDecision.Existing(agent)
    else ReplyAgentDecision.Conflict
}
