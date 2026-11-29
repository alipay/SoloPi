package com.alipay.pi.data.model

import com.google.gson.annotations.SerializedName

data class OpenAIRequest(
    val model: String,
    val messages: List<OpenAIMessage>,
    val stream: Boolean = true,
    @SerializedName("max_tokens") val maxTokens: Int = 8192,
    val temperature: Float = 0.7f
)

data class OpenAIMessage(
    val role: String,
    val content: String
)
