package com.alipay.pi.data.repository

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.skillConfigDataStore: DataStore<Preferences> by preferencesDataStore(name = "skill_config")

/**
 * Data class representing a custom skill definition loaded via ADB or created by user.
 *
 * @param id Unique skill identifier
 * @param displayName Human-readable name
 * @param description Skill description — also serves as the LLM prompt context when a tool
 *   in this skill is called. Write it so both humans and the LLM can understand what the
 *   skill does and how to use its tools.
 * @param toolsJson JSON array of tool definitions
 * @param skillMdContent Full SKILL.md content (for skills imported from PC format)
 * @param scriptsDir Relative path to scripts directory under filesDir/skill_scripts/ (e.g., "pdf-zh")
 * @param source Source of the skill: "json" (legacy JSON import), "skillmd" (PC SKILL.md import), "user" (user-created)
 * @param createdAt Creation timestamp
 * @param updatedAt Last update timestamp
 */
data class CustomSkillDef(
    val id: String,
    val displayName: String,
    val description: String = "",
    val toolsJson: String = "[]",
    val skillMdContent: String = "",
    val scriptsDir: String = "",
    val source: String = "json",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Persists skill enable/disable state and custom skill definitions using DataStore.
 */
@Singleton
class SkillConfigRepository @Inject constructor(
    private val context: Context,
    private val gson: Gson
) {
    companion object {
        private const val TAG = "SkillConfigRepository"
    }

    private object Keys {
        val DISABLED_SKILL_IDS = stringSetPreferencesKey("disabled_skill_ids")
        val CUSTOM_SKILLS_JSON = stringPreferencesKey("custom_skills_json")
    }

    /** Flow of disabled skill IDs */
    val disabledSkillIdsFlow: Flow<Set<String>> = context.skillConfigDataStore.data.map { prefs ->
        prefs[Keys.DISABLED_SKILL_IDS] ?: emptySet()
    }

    /** Flow of custom skill definitions */
    val customSkillsFlow: Flow<List<CustomSkillDef>> = context.skillConfigDataStore.data.map { prefs ->
        val json = prefs[Keys.CUSTOM_SKILLS_JSON]
        if (json.isNullOrBlank()) {
            emptyList()
        } else {
            try {
                val type = object : TypeToken<List<CustomSkillDef>>() {}.type
                val raw: List<CustomSkillDef> = gson.fromJson<List<CustomSkillDef>>(json, type) ?: emptyList()
                // Migrate legacy promptTemplate into description if needed.
                // Old JSON may contain "promptTemplate" field; Gson silently ignores unknown
                // fields, so we parse as List<Map> first to extract it.
                raw
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse custom skills", e)
                emptyList()
            }
        }
    }

    /**
     * Migrate legacy `promptTemplate` field into `description`.
     * Old persisted JSON may contain "promptTemplate" which was merged into description.
     * This reads the raw JSON, detects leftover promptTemplate values, and merges them
     * into description on first access after upgrade.
     */
    private suspend fun migratePromptTemplateIfNeeded() {
        context.skillConfigDataStore.edit { prefs ->
            val json = prefs[Keys.CUSTOM_SKILLS_JSON]
            if (json.isNullOrBlank()) return@edit
            try {
                val type = object : TypeToken<List<Map<String, Any>>>() {}.type
                val rawList: List<Map<String, Any>> = gson.fromJson(json, type) ?: return@edit
                var changed = false
                val migrated = rawList.map { map ->
                    val pt = map["promptTemplate"] as? String
                    val desc = map["description"] as? String ?: ""
                    if (!pt.isNullOrBlank() && desc.isBlank()) {
                        // promptTemplate had content but description was empty → migrate
                        changed = true
                        map.toMutableMap().apply {
                            remove("promptTemplate")
                            put("description", pt)
                        }
                    } else if (map.containsKey("promptTemplate")) {
                        // promptTemplate exists but description already has content → just drop promptTemplate
                        changed = true
                        map.toMutableMap().apply { remove("promptTemplate") }
                    } else {
                        map
                    }
                }
                if (changed) {
                    prefs[Keys.CUSTOM_SKILLS_JSON] = gson.toJson(migrated)
                    Log.i(TAG, "Migrated legacy promptTemplate into description")
                }
            } catch (e: Exception) {
                Log.w(TAG, "promptTemplate migration check failed", e)
            }
        }
    }

    /** Check if a skill is enabled */
    suspend fun isSkillEnabled(skillId: String): Boolean {
        val disabled = disabledSkillIdsFlow.first()
        return !disabled.contains(skillId)
    }

    /** Enable a skill */
    suspend fun enableSkill(skillId: String) {
        context.skillConfigDataStore.edit { prefs ->
            val current = prefs[Keys.DISABLED_SKILL_IDS] ?: emptySet()
            prefs[Keys.DISABLED_SKILL_IDS] = current - skillId
        }
    }

    /** Disable a skill */
    suspend fun disableSkill(skillId: String) {
        context.skillConfigDataStore.edit { prefs ->
            val current = prefs[Keys.DISABLED_SKILL_IDS] ?: emptySet()
            prefs[Keys.DISABLED_SKILL_IDS] = current + skillId
        }
    }

    /** Set skill enabled state */
    suspend fun setSkillEnabled(skillId: String, enabled: Boolean) {
        if (enabled) enableSkill(skillId) else disableSkill(skillId)
    }

    /** Get all custom skill definitions */
    suspend fun getCustomSkills(): List<CustomSkillDef> {
        migratePromptTemplateIfNeeded()
        return customSkillsFlow.first()
    }

    /** Add or update a custom skill definition */
    suspend fun saveCustomSkill(skillDef: CustomSkillDef) {
        context.skillConfigDataStore.edit { prefs ->
            val json = prefs[Keys.CUSTOM_SKILLS_JSON]
            val skills = if (json.isNullOrBlank()) {
                mutableListOf()
            } else {
                try {
                    val type = object : TypeToken<MutableList<CustomSkillDef>>() {}.type
                    gson.fromJson<MutableList<CustomSkillDef>>(json, type) ?: mutableListOf()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse custom skills for save", e)
                    mutableListOf()
                }
            }
            val index = skills.indexOfFirst { it.id == skillDef.id }
            val updated = if (index >= 0) {
                skillDef.copy(updatedAt = System.currentTimeMillis())
            } else {
                skillDef.copy(createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis())
            }
            if (index >= 0) {
                skills[index] = updated
            } else {
                skills.add(updated)
            }
            prefs[Keys.CUSTOM_SKILLS_JSON] = gson.toJson(skills)
        }
    }

    /** Delete a custom skill definition */
    suspend fun deleteCustomSkill(skillId: String) {
        context.skillConfigDataStore.edit { prefs ->
            val json = prefs[Keys.CUSTOM_SKILLS_JSON]
            val skills = if (json.isNullOrBlank()) {
                mutableListOf()
            } else {
                try {
                    val type = object : TypeToken<MutableList<CustomSkillDef>>() {}.type
                    gson.fromJson<MutableList<CustomSkillDef>>(json, type) ?: mutableListOf()
                } catch (e: Exception) {
                    mutableListOf()
                }
            }
            skills.removeAll { it.id == skillId }
            prefs[Keys.CUSTOM_SKILLS_JSON] = gson.toJson(skills)
        }
        // Also remove from disabled set if present
        enableSkill(skillId)
    }

    /** Import a custom skill from JSON (used by ADB import) */
    suspend fun importCustomSkill(skillDef: CustomSkillDef): Boolean {
        return try {
            saveCustomSkill(skillDef)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import custom skill: ${skillDef.id}", e)
            false
        }
    }
}
