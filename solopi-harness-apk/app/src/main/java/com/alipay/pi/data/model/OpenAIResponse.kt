package com.alipay.pi.data.model

import com.google.gson.annotations.SerializedName

data class OpenAIStreamChunk(
    val id: String?,
    val choices: List<StreamChoice>?,
    val model: String?
)

data class StreamChoice(
    val index: Int,
    val delta: DeltaContent?,
    @SerializedName("finish_reason") val finishReason: String?
)

data class DeltaContent(
    val role: String?,
    val content: String?,
    @SerializedName("reasoning_content") val reasoningContent: String? = null
)
