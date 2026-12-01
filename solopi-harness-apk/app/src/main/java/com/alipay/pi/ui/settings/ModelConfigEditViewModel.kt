package com.alipay.pi.ui.settings

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.R
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.ModelApiProtocol
import com.alipay.pi.data.model.ModelDefaults
import com.alipay.pi.data.model.ModelProfile
import com.alipay.pi.data.model.ModelProviderPreset
import com.alipay.pi.data.repository.CatalogModel
import com.alipay.pi.data.repository.ChatRepository
import com.alipay.pi.data.repository.ConfigRepository
import com.alipay.pi.data.repository.ModelProviderHttpError
import com.alipay.pi.data.repository.ModelProviderNetwork
import com.alipay.pi.data.repository.OpenRouterAuthError
import com.alipay.pi.data.repository.OpenRouterAuthException
import com.alipay.pi.data.repository.OpenRouterAuthorization
import com.alipay.pi.data.repository.modelBaseUrl
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import javax.inject.Inject

internal enum class ModelEditOperation {
    LOADING_PROFILE, DISCOVERING, AUTHORIZING, TESTING, SAVING
}

internal data class ModelEditFeedback(@param:StringRes val text: Int, val httpStatus: Int? = null)

internal data class ModelEditState(
    val provider: ModelProviderPreset = ModelProviderPreset.DEEPSEEK,
    val displayName: String = "",
    val baseUrl: String = provider.baseUrl,
    val apiKey: String = "",
    val modelName: String = "",
    val protocol: ModelApiProtocol = provider.protocol,
    val maxTokens: String = ModelDefaults.MAX_TOKENS.toString(),
    val temperature: String = ModelDefaults.TEMPERATURE.toString(),
    val catalog: List<CatalogModel> = emptyList(),
    val selectedModel: CatalogModel? = null,
    val authorized: Boolean = false,
    val operation: ModelEditOperation? = null,
    val feedback: ModelEditFeedback? = null,
    val saved: Boolean = false,
    val profileMissing: Boolean = false
) {
    val requestBaseUrl: String get() = selectedModel?.baseUrl ?: baseUrl
    val requestProtocol: ModelApiProtocol get() = selectedModel?.protocol ?: protocol
    val hasCredential: Boolean get() = !provider.requiresKey || apiKey.isNotBlank()
    val readyToDiscover: Boolean get() = operation == null && !profileMissing && !saved &&
        modelBaseUrl(baseUrl) != null && hasCredential
    val readyToSave: Boolean get() = readyToDiscover && modelName.isNotBlank()
}

@HiltViewModel
class ModelConfigEditViewModel @Inject internal constructor(
    private val configRepository: ConfigRepository,
    private val chatRepository: ChatRepository,
    private val network: ModelProviderNetwork,
    private val openRouter: OpenRouterAuthorization
) : ViewModel() {
    private var loaded = false
    private var editingProfile: ModelProfile? = null
    private var authorizationJob: Job? = null
    private var authorizationPreviousState: ModelEditState? = null
    private val mutableState = MutableStateFlow(ModelEditState())
    internal val state = mutableState.asStateFlow()

    fun loadProfile(profileId: String?) {
        if (loaded) return
        loaded = true
        if (profileId == null) return
        mutableState.value = ModelEditState(operation = ModelEditOperation.LOADING_PROFILE)
        viewModelScope.launch {
            editingProfile = configRepository.profilesFlow.first().firstOrNull { it.id == profileId }
            val profile = editingProfile
            mutableState.value = if (profile == null) {
                ModelEditState(profileMissing = true, feedback = ModelEditFeedback(R.string.model_setup_profile_missing))
            } else {
                ModelEditState(
                    provider = ModelProviderPreset.forId(profile.providerId) ?: ModelProviderPreset.CUSTOM,
                    displayName = profile.displayName,
                    baseUrl = profile.baseUrl,
                    apiKey = profile.apiKey,
                    modelName = profile.modelName,
                    protocol = profile.toModelConfig().protocol,
                    maxTokens = profile.maxTokens.toString(),
                    temperature = profile.temperature.toString()
                )
            }
        }
    }

    internal fun selectProvider(provider: ModelProviderPreset) = edit { previous ->
        if (previous.provider == provider) previous else ModelEditState(provider)
    }

    internal fun setBaseUrl(value: String) = edit { it.copy(baseUrl = value, catalog = emptyList(), selectedModel = null) }
    internal fun setApiKey(value: String) = edit { it.copy(apiKey = value, catalog = emptyList()) }
    internal fun setModelName(value: String) = edit { it.copy(modelName = value, selectedModel = null) }
    internal fun setDisplayName(value: String) = edit { it.copy(displayName = value) }
    internal fun setProtocol(protocol: ModelApiProtocol) = edit { it.copy(protocol = protocol, catalog = emptyList(), selectedModel = null) }
    internal fun setMaxTokens(value: String) = edit { it.copy(maxTokens = value) }
    internal fun setTemperature(value: String) = edit { it.copy(temperature = value) }
    internal fun selectModel(model: CatalogModel) = edit { it.copy(modelName = model.id, selectedModel = model) }

    internal fun discoverModels() {
        val state = mutableState.value.takeIf { it.readyToDiscover } ?: return
        mutableState.value = state.copy(operation = ModelEditOperation.DISCOVERING, feedback = null)
        viewModelScope.launch {
            try {
                val models = network.list(state.provider, state.baseUrl, state.protocol, state.apiKey.trim())
                mutableState.value = state.copy(
                    catalog = models,
                    selectedModel = models.firstOrNull { it.id == state.modelName.trim() } ?: state.selectedModel,
                    feedback = if (models.isEmpty()) ModelEditFeedback(R.string.model_setup_empty_catalog) else null
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                mutableState.value = state.copy(feedback = feedback(error, R.string.model_setup_catalog_failed))
            } catch (_: IllegalArgumentException) {
                mutableState.value = state.copy(feedback = ModelEditFeedback(R.string.model_setup_catalog_failed))
            }
        }
    }

    internal fun authorizeOpenRouter(openBrowser: (String) -> Unit) {
        val previous = mutableState.value.takeIf { it.operation == null } ?: return
        val openRouter = ModelEditState(provider = ModelProviderPreset.OPENROUTER)
        authorizationPreviousState = previous
        mutableState.value = openRouter.copy(operation = ModelEditOperation.AUTHORIZING)
        authorizationJob = viewModelScope.launch {
            try {
                val key = this@ModelConfigEditViewModel.openRouter.authorize(openBrowser)
                authorizationPreviousState = null
                mutableState.value = openRouter.copy(apiKey = key, authorized = true)
                discoverModels()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                authorizationPreviousState = null
                mutableState.value = previous.copy(feedback = feedback(error, R.string.model_setup_auth_failed))
            }
        }
    }

    internal fun cancelAuthorization() {
        if (mutableState.value.operation != ModelEditOperation.AUTHORIZING) return
        authorizationJob?.cancel()
        mutableState.value = authorizationPreviousState ?: ModelEditState(provider = ModelProviderPreset.OPENROUTER)
        authorizationPreviousState = null
    }

    internal fun save(testFirst: Boolean, activate: Boolean = false) {
        val state = mutableState.value.takeIf { it.readyToSave } ?: return
        val maxTokens = state.maxTokens.trim().toIntOrNull()?.takeIf { it > 0 }
        val temperature = if (state.requestProtocol == ModelApiProtocol.CHAT_COMPLETIONS) {
            state.temperature.trim().toFloatOrNull()?.takeIf { it in 0f..2f }
        } else {
            editingProfile?.temperature ?: ModelDefaults.TEMPERATURE
        }
        if (maxTokens == null || temperature == null) {
            mutableState.value = state.copy(feedback = ModelEditFeedback(R.string.model_setup_invalid_options))
            return
        }
        val model = state.modelName.trim()
        val existing = editingProfile
        val profile = (existing ?: ModelProfile(isDefault = false)).copy(
            displayName = state.displayName.trim().ifBlank { model },
            baseUrl = state.requestBaseUrl.trim().trimEnd('/'),
            apiKey = state.apiKey.trim(),
            modelName = model,
            maxTokens = maxTokens,
            temperature = temperature,
            protocol = state.requestProtocol,
            providerId = state.provider.name
        )
        mutableState.value = state.copy(
            operation = if (testFirst) ModelEditOperation.TESTING else ModelEditOperation.SAVING,
            feedback = null
        )
        viewModelScope.launch {
            if (testFirst) {
                try {
                    val success = withTimeoutOrNull(45_000L) {
                        val config = profile.toModelConfig().copy(maxTokens = maxTokens.coerceAtMost(1024))
                        var receivedText = false
                        chatRepository.streamChat(config, listOf(ChatMessage(role = "user", content = "Reply with OK.")))
                            .collect { if (it.isNotBlank()) receivedText = true }
                        receivedText
                    }
                    if (success != true) {
                        mutableState.value = state.copy(feedback = ModelEditFeedback(
                            if (success == null) R.string.model_setup_test_timeout else R.string.model_setup_test_failed
                        ))
                        return@launch
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    mutableState.value = state.copy(feedback = feedback(error, R.string.model_setup_test_failed))
                    return@launch
                }
            }
            mutableState.value = state.copy(operation = ModelEditOperation.SAVING)
            try {
                val saved = if (existing == null) {
                    configRepository.addProfile(profile, activate = activate)
                    true
                } else {
                    configRepository.updateProfile(profile)
                }
                mutableState.value = if (saved) state.copy(saved = true) else state.copy(
                    profileMissing = true, feedback = ModelEditFeedback(R.string.model_setup_profile_missing)
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableState.value = state.copy(feedback = ModelEditFeedback(R.string.model_setup_save_failed))
            }
        }
    }

    private fun edit(change: (ModelEditState) -> ModelEditState) {
        val state = mutableState.value
        if (state.operation == null && !state.profileMissing) mutableState.value = change(state).copy(feedback = null)
    }

    private fun feedback(error: Exception, @StringRes fallback: Int): ModelEditFeedback {
        val authError = (error as? OpenRouterAuthException)?.error
        if (authError == OpenRouterAuthError.DENIED) return ModelEditFeedback(R.string.model_setup_auth_denied)
        if (authError == OpenRouterAuthError.TIMEOUT) return ModelEditFeedback(R.string.model_setup_auth_timeout)
        val status = (error as? ModelProviderHttpError)?.status
            ?: error.message?.takeIf { it.startsWith("HTTP ") }?.removePrefix("HTTP ")?.toIntOrNull()
        return if (status == null) ModelEditFeedback(fallback) else ModelEditFeedback(R.string.model_setup_http_error, status)
    }
}
