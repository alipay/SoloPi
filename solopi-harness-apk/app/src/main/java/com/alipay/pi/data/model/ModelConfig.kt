package com.alipay.pi.data.model

data class ModelConfig(
    val baseUrl: String = ModelDefaults.BASE_URL,
    val apiKey: String = ModelDefaults.API_KEY,
    val modelName: String = ModelDefaults.MODEL_NAME,
    val maxTokens: Int = ModelDefaults.MAX_TOKENS,
    val temperature: Float = ModelDefaults.TEMPERATURE,
    val protocol: ModelApiProtocol = ModelApiProtocol.CHAT_COMPLETIONS,
    val providerId: String? = null
)
