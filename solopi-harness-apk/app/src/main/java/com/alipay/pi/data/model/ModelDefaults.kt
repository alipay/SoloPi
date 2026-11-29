package com.alipay.pi.data.model

/**
 * Single source of truth for default model configuration values.
 * All model-related defaults (ModelConfig, ModelProfile, ConfigRepository) must reference this object
 * instead of hardcoding their own values.
 */
object ModelDefaults {
    const val BASE_URL = ""
    const val API_KEY = ""
    const val MODEL_NAME = ""
    const val MAX_TOKENS = 8192
    const val TEMPERATURE = 0.7f
    const val DISPLAY_NAME = "Custom model"
}
