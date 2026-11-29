package com.alipay.pi.a2a

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private val Context.a2aDataStore by preferencesDataStore(name = "a2a_endpoints")

/**
 * Remote A2A agent endpoint configuration, persisted in DataStore. Each entry binds a display name
 * to a JSON-RPC base URL plus non-sensitive headers. Credentials are stored separately by
 * [A2ACredentialStore] and never serialized into this model's DataStore representation. The PC Agent (or any external agent
 * the phone delegates to) is registered here so [A2ARegistry] can route tasks to it.
 *
 * Wire-up: [A2AEndpointRepository] owns the raw config; [A2AService] enumerates these as remote
 * [A2AAgentCard]s in the [A2ARegistry] at startup / on change.
 */
data class A2AEndpointConfig(
    val agentId: String,
    val name: String,
    val url: String,
    val role: String = "orchestrator",
    val description: String = "",
    val headers: Map<String, String> = emptyMap(),
    val hasCredential: Boolean = false
)

@Singleton
class A2AEndpointRepository @Inject constructor(
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
    private val gson: Gson,
    private val credentialStore: A2ACredentialStore,
    private val accessTokenStore: A2AAccessTokenStore
) {
    companion object { private val KEY = stringPreferencesKey("endpoints") }

    private val type = object : TypeToken<List<A2AEndpointConfig>>() {}.type
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch { scrubLegacyPlaintextCredentials() }
    }

    val endpointsFlow: Flow<List<A2AEndpointConfig>> = context.a2aDataStore.data.map { p ->
        val json = p[KEY]
        if (json.isNullOrBlank()) emptyList()
        else readConfigs(json)
    }

    suspend fun getAll(): List<A2AEndpointConfig> = endpointsFlow.first()

    suspend fun upsert(cfg: A2AEndpointConfig, developmentBearer: String = "") {
        val normalizedUrl = A2ASecurityPolicy.validateEndpoint(cfg.url, com.alipay.pi.BuildConfig.DEBUG)
        A2ASecurityPolicy.validateHeaders(cfg.headers)
        if (!com.alipay.pi.BuildConfig.DEBUG && developmentBearer.isNotBlank()) {
            throw A2ASecurityException(A2ASecurityPolicy.DEVELOPMENT_CREDENTIAL_DISABLED)
        }
        val existing = getAll().firstOrNull { it.agentId == cfg.agentId }
        val previousCredential = if (developmentBearer.isNotBlank()) {
            credentialStore.getDevelopmentBearer(cfg.agentId)
        } else {
            null
        }
        val hasCredential = when {
            developmentBearer.isNotBlank() -> {
                credentialStore.putDevelopmentBearer(cfg.agentId, developmentBearer)
                true
            }
            existing != null -> existing.hasCredential && credentialStore.contains(cfg.agentId)
            else -> false
        }
        val persisted = cfg.copy(
            url = normalizedUrl,
            hasCredential = hasCredential
        )
        try {
            context.a2aDataStore.edit { p ->
                val list = readConfigs(p[KEY]).toMutableList()
                val i = list.indexOfFirst { it.agentId == cfg.agentId }
                if (i >= 0) list[i] = persisted else list += persisted
                p[KEY] = gson.toJson(list)
            }
        } catch (error: Exception) {
            if (developmentBearer.isNotBlank()) {
                if (previousCredential != null) {
                    credentialStore.putDevelopmentBearer(cfg.agentId, previousCredential)
                } else {
                    credentialStore.remove(cfg.agentId)
                }
            }
            throw error
        }
    }

    suspend fun remove(agentId: String) {
        credentialStore.remove(agentId)
        accessTokenStore.remove(agentId)
        context.a2aDataStore.edit { p ->
            val list = readConfigs(p[KEY]).filter { it.agentId != agentId }
            p[KEY] = gson.toJson(list)
        }
    }

    suspend fun clearCredential(agentId: String) {
        credentialStore.remove(agentId)
        accessTokenStore.remove(agentId)
        context.a2aDataStore.edit { p ->
            val list = readConfigs(p[KEY]).map { config ->
                if (config.agentId == agentId) config.copy(hasCredential = false) else config
            }
            p[KEY] = gson.toJson(list)
        }
    }

    /** Look up the config for a card's exact normalized endpoint URL. */
    suspend fun findByEndpoint(endpoint: String): A2AEndpointConfig? {
        val normalized = A2ASecurityPolicy.validateEndpoint(endpoint, com.alipay.pi.BuildConfig.DEBUG)
        return getAll().firstOrNull { it.url.removeSuffix("/") == normalized }
    }

    private suspend fun scrubLegacyPlaintextCredentials() {
        context.a2aDataStore.edit { preferences ->
            val raw = preferences[KEY] ?: return@edit
            val sanitized = readConfigs(raw).map { config ->
                config.copy(
                    headers = A2ASecurityPolicy.sanitizeLegacyHeaders(config.headers.orEmpty())
                )
            }
            val sanitizedJson = gson.toJson(sanitized)
            if (sanitizedJson != raw) preferences[KEY] = sanitizedJson
        }
    }

    private fun readConfigs(json: String?): List<A2AEndpointConfig> {
        val configs = json?.let {
            runCatching { gson.fromJson<List<A2AEndpointConfig>>(it, type) }.getOrNull()
        } ?: emptyList()
        return configs.map { config ->
            A2AEndpointConfig(
                agentId = config.agentId ?: "",
                name = config.name ?: "",
                url = config.url ?: "",
                role = config.role ?: "orchestrator",
                description = config.description ?: "",
                headers = A2ASecurityPolicy.sanitizeLegacyHeaders(config.headers.orEmpty()),
                hasCredential = config.hasCredential
            )
        }
    }
}
