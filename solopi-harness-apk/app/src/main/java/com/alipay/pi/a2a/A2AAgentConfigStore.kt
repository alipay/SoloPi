package com.alipay.pi.a2a

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.a2aConfigStore: DataStore<Preferences> by preferencesDataStore(name = "a2a_agent_config")

/**
 * Per-specialist user overrides applied on top of each agent's built-in [A2AAgentCard]. Empty/null
 * fields mean "use the built-in default". This is what makes the 5 A2A agents independently
 * configurable: a user can pin each one's model profile and edit its identity prompt without any
 * code change, persisted across restarts.
 *
 * Only the two knobs the spec asks for ("独立配置模型与身份") are user-editable here:
 *   - modelProfileId → which [com.alipay.pi.data.model.ModelProfile] that agent's LLM calls use
 *   - systemPrompt → the agent's identity prompt (the built-in default when blank)
 *
 * Stored as a JSON map keyed by agent id under [KEY_OVERRIDES]. Non-editable card fields (role,
 * capabilities, agentId, isLocal) always come from the built-in card.
 */
@Singleton
class A2AAgentConfigStore @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val gson: Gson
) {
    companion object {
        private const val TAG = "A2AAgentConfigStore"
        private val KEY_OVERRIDES = stringPreferencesKey("agent_overrides")
    }

    /** One agent's user-editable overrides. */
    data class Overrides(
        val modelProfileId: String? = null,
        val systemPrompt: String? = null
    ) {
        /** True when nothing is overridden — agent runs on pure defaults. */
        val isEmpty: Boolean get() = modelProfileId.isNullOrBlank() && systemPrompt.isNullOrBlank()
    }

    private val mapType = object : TypeToken<Map<String, Overrides>>() {}.type

    /** Flow of all overrides keyed by agent id. */
    val overridesFlow: Flow<Map<String, Overrides>> = context.a2aConfigStore.data.map { prefs ->
        val json = prefs[KEY_OVERRIDES]
        if (json.isNullOrBlank()) emptyMap()
        else try { gson.fromJson<Map<String, Overrides>>(json, mapType) ?: emptyMap() }
        catch (e: Exception) { emptyMap() }
    }

    /** Current overrides for one agent (empty if none stored). */
    suspend fun get(agentId: String): Overrides = overridesFlow.first()[agentId] ?: Overrides()

    /** Persist overrides for one agent. Empty overrides are stored (effectively "reset to default"). */
    suspend fun set(agentId: String, overrides: Overrides) {
        context.a2aConfigStore.edit { prefs ->
            val current = prefs[KEY_OVERRIDES].let { json ->
                if (json.isNullOrBlank()) emptyMap()
                else try { gson.fromJson<Map<String, Overrides>>(json, mapType) ?: emptyMap() }
                catch (e: Exception) { emptyMap() }
            }.toMutableMap().apply { this[agentId] = overrides }
            prefs[KEY_OVERRIDES] = gson.toJson(current)
        }
    }

    /** Apply [overrides] on top of a built-in [card], producing the effective card the agent runs with. */
    fun applyOverrides(card: A2AAgentCard, overrides: Overrides): A2AAgentCard = card.copy(
        modelProfileId = overrides.modelProfileId?.takeIf { it.isNotBlank() } ?: card.modelProfileId,
        systemPrompt = overrides.systemPrompt?.takeIf { it.isNotBlank() } ?: card.systemPrompt
    )
}
