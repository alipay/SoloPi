package com.alipay.pi.data.repository

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.alipay.pi.data.model.ModelConfig
import com.alipay.pi.data.model.ModelDefaults
import com.alipay.pi.data.model.ModelProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "model_config")

@Singleton
class ConfigRepository @Inject constructor(
    private val context: Context,
    private val gson: Gson
) {

    companion object {
        private const val TAG = "ConfigRepository"

        /** Default model profile shipped with the app. */
        val DEFAULT_PROFILE = ModelProfile(
            displayName = ModelDefaults.DISPLAY_NAME,
            baseUrl = ModelDefaults.BASE_URL,
            apiKey = ModelDefaults.API_KEY,
            modelName = ModelDefaults.MODEL_NAME,
            maxTokens = ModelDefaults.MAX_TOKENS,
            temperature = ModelDefaults.TEMPERATURE,
            isDefault = true
        )
    }

    private object Keys {
        // Legacy keys (for migration)
        val BASE_URL = stringPreferencesKey("base_url")
        val API_KEY = stringPreferencesKey("api_key")
        val MODEL_NAME = stringPreferencesKey("model_name")
        // New keys
        val MODEL_PROFILES = stringPreferencesKey("model_profiles")
        val ACTIVE_MODEL_ID = stringPreferencesKey("active_model_id")
    }

    private val profileListType = object : TypeToken<List<ModelProfile>>() {}.type

    private fun storedProfiles(prefs: Preferences): List<ModelProfile> {
        val json = prefs[Keys.MODEL_PROFILES] ?: return emptyList()
        return try {
            gson.fromJson<List<ModelProfile>>(json, profileListType) ?: emptyList()
        } catch (error: Exception) {
            Log.e(TAG, "Failed to parse model profiles")
            emptyList()
        }
    }

    private fun ModelProfile.forUse(): ModelProfile {
        val encrypted = encryptedApiKey ?: return this
        return copy(apiKey = ModelKeyCipher.decrypt(id, encrypted).orEmpty(), encryptedApiKey = null)
    }

    private fun ModelProfile.forStorage(): ModelProfile {
        if (apiKey.isEmpty()) return this
        return copy(apiKey = "", encryptedApiKey = ModelKeyCipher.encrypt(id, apiKey))
    }

    val profilesFlow: Flow<List<ModelProfile>> = context.dataStore.data.map { prefs ->
        storedProfiles(prefs).map { it.forUse() }
    }.flowOn(Dispatchers.IO)

    val activeProfileFlow: Flow<ModelProfile?> = context.dataStore.data.map { prefs ->
        val activeId = prefs[Keys.ACTIVE_MODEL_ID]
        storedProfiles(prefs).find { it.id == activeId }?.forUse()
    }.flowOn(Dispatchers.IO)

    /**
     * Backward-compatible ModelConfig flow for ChatViewModel/ChatRepository.
     */
    val configFlow: Flow<ModelConfig> = activeProfileFlow.map { profile ->
        profile?.toModelConfig() ?: ModelConfig()
    }

    suspend fun saveProfiles(profiles: List<ModelProfile>) = withContext(Dispatchers.IO) {
        val encoded = profiles.map { it.forStorage() }
        context.dataStore.edit { it[Keys.MODEL_PROFILES] = gson.toJson(encoded) }
        Unit
    }

    suspend fun setActiveModelId(id: String) {
        context.dataStore.edit { it[Keys.ACTIVE_MODEL_ID] = id }
    }

    suspend fun addProfile(profile: ModelProfile, activate: Boolean = false): ModelProfile = withContext(Dispatchers.IO) {
        val encoded = profile.forStorage()
        val prefs = context.dataStore.edit { prefs ->
            val existing = storedProfiles(prefs)
            val isFirst = existing.isEmpty()
            val makeDefault = isFirst || profile.isDefault ||
                (activate && existing.none { it.baseUrl.isNotBlank() && it.modelName.isNotBlank() })
            val rest = if (makeDefault) existing.map { it.copy(isDefault = false) } else existing
            prefs[Keys.MODEL_PROFILES] = gson.toJson(rest + encoded.copy(isDefault = makeDefault))
            if (isFirst || activate) prefs[Keys.ACTIVE_MODEL_ID] = profile.id
        }
        storedProfiles(prefs).first { it.id == profile.id }.forUse()
    }

    suspend fun updateProfile(profile: ModelProfile): Boolean = withContext(Dispatchers.IO) {
        val encoded = profile.forStorage()
        var updated = false
        context.dataStore.edit { prefs ->
            val existing = storedProfiles(prefs)
            if (existing.none { it.id == profile.id }) return@edit
            val profiles = existing.map {
                if (it.id == profile.id) encoded.copy(isDefault = it.isDefault) else it
            }
            prefs[Keys.MODEL_PROFILES] = gson.toJson(profiles)
            updated = true
        }
        updated
    }

    suspend fun deleteProfile(id: String) {
        context.dataStore.edit { prefs ->
            val profiles = storedProfiles(prefs).toMutableList()
            if (profiles.size <= 1) return@edit
            val removed = profiles.find { it.id == id } ?: return@edit
            profiles.remove(removed)
            if (removed.isDefault) profiles[0] = profiles[0].copy(isDefault = true)
            prefs[Keys.MODEL_PROFILES] = gson.toJson(profiles)
            if (prefs[Keys.ACTIVE_MODEL_ID] == id) {
                prefs[Keys.ACTIVE_MODEL_ID] = (profiles.firstOrNull { it.isDefault } ?: profiles.first()).id
            }
        }
    }

    suspend fun setDefault(id: String) {
        context.dataStore.edit { prefs ->
            val profiles = storedProfiles(prefs)
            if (profiles.none { it.id == id }) return@edit
            prefs[Keys.MODEL_PROFILES] = gson.toJson(profiles.map { it.copy(isDefault = it.id == id) })
        }
    }

    /**
     * Perform migration from legacy single-config keys to ModelProfile format.
     * Also ensures at least the default profile exists on fresh installs.
     * Should be called once at app startup.
     */
    suspend fun ensureMigrated() {
        context.dataStore.edit { prefs ->
            // If model_profiles already exists, skip
            if (!prefs[Keys.MODEL_PROFILES].isNullOrBlank()) return@edit

            val oldBaseUrl = prefs[Keys.BASE_URL]
            val oldApiKey = prefs[Keys.API_KEY]
            val oldModelName = prefs[Keys.MODEL_NAME]

            if (!oldBaseUrl.isNullOrEmpty() || !oldApiKey.isNullOrEmpty() || !oldModelName.isNullOrEmpty()) {
                // Migrate legacy single-config to a profile
                val profile = ModelProfile(
                    displayName = oldModelName?.ifBlank { "默认模型" } ?: "默认模型",
                    baseUrl = oldBaseUrl ?: ModelConfig().baseUrl,
                    apiKey = oldApiKey ?: ModelConfig().apiKey,
                    modelName = oldModelName ?: ModelConfig().modelName,
                    isDefault = true
                )
                prefs[Keys.MODEL_PROFILES] = gson.toJson(listOf(profile.forStorage()))
                prefs[Keys.ACTIVE_MODEL_ID] = profile.id
                // Clean up legacy keys
                prefs.remove(Keys.BASE_URL)
                prefs.remove(Keys.API_KEY)
                prefs.remove(Keys.MODEL_NAME)
                Log.d(TAG, "Migrated legacy config to ModelProfile: ${profile.displayName}")
            } else {
                // Fresh install: create the built-in default profile
                val default = DEFAULT_PROFILE
                prefs[Keys.MODEL_PROFILES] = gson.toJson(listOf(default))
                prefs[Keys.ACTIVE_MODEL_ID] = default.id
                Log.d(TAG, "Created default model profile: ${default.displayName}")
            }
        }
    }

    /** Legacy save method for callers that replace the active configuration. */
    suspend fun saveConfig(config: ModelConfig) = withContext(Dispatchers.IO) {
        context.dataStore.edit { prefs ->
            val profiles = storedProfiles(prefs).toMutableList()
            if (profiles.isEmpty()) return@edit
            val index = profiles.indexOfFirst { it.id == prefs[Keys.ACTIVE_MODEL_ID] }.coerceAtLeast(0)
            val profile = profiles[index].copy(
                baseUrl = config.baseUrl,
                apiKey = config.apiKey,
                encryptedApiKey = null,
                modelName = config.modelName,
                maxTokens = config.maxTokens,
                temperature = config.temperature,
                protocol = config.protocol,
                providerId = config.providerId
            )
            profiles[index] = profile.forStorage()
            prefs[Keys.MODEL_PROFILES] = gson.toJson(profiles)
            prefs[Keys.ACTIVE_MODEL_ID] = profile.id
        }
        Unit
    }
}
