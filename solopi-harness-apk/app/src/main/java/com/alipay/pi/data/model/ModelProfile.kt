package com.alipay.pi.data.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * Represents a single model configuration profile.
 * Supports multiple model profiles so users can switch between different AI models.
 */
data class ModelProfile(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String = ModelDefaults.DISPLAY_NAME,
    val baseUrl: String = ModelDefaults.BASE_URL,
    val apiKey: String = ModelDefaults.API_KEY,
    val modelName: String = ModelDefaults.MODEL_NAME,
    val maxTokens: Int = ModelDefaults.MAX_TOKENS,
    val temperature: Float = ModelDefaults.TEMPERATURE,
    val isDefault: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val protocol: ModelApiProtocol? = null,
    val providerId: String? = null,
    internal val encryptedApiKey: String? = null
) {
    /**
     * Convert to legacy ModelConfig for backward compatibility with ChatRepository.
     */
    fun toModelConfig(): ModelConfig = ModelConfig(
        baseUrl = baseUrl,
        apiKey = apiKey,
        modelName = modelName,
        maxTokens = maxTokens,
        temperature = temperature,
        protocol = protocol ?: ModelApiProtocol.CHAT_COMPLETIONS,
        providerId = providerId
    )

    /**
     * Extract a short provider name from baseUrl for display purposes.
     */
    val providerName: String
        get() {
            val preset = ModelProviderPreset.forId(providerId)
            if (preset != null && preset != ModelProviderPreset.CUSTOM) return preset.label
            val host = baseUrl.toHttpUrlOrNull()?.host ?: return ""
            if (':' in host || host.all { it.isDigit() || it == '.' }) return host
            val parts = host.split('.')
            return if (parts.size >= 2) parts[parts.size - 2] else host
        }
}
