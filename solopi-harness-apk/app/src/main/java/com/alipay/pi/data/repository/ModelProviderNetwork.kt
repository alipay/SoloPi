package com.alipay.pi.data.repository

import com.alipay.pi.data.model.ModelApiProtocol
import com.alipay.pi.data.model.ModelProviderPreset
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resumeWithException

internal data class CatalogModel(
    val id: String,
    val label: String,
    val baseUrl: String,
    val protocol: ModelApiProtocol
)

internal class ModelProviderHttpError(val status: Int) : IOException("HTTP $status")

internal class ModelProviderNetwork @Inject constructor(client: OkHttpClient) {
    private val client = client.newBuilder()
        .followRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun list(
        provider: ModelProviderPreset,
        baseUrl: String,
        protocol: ModelApiProtocol,
        apiKey: String
    ): List<CatalogModel> {
        val base = modelBaseUrl(baseUrl) ?: throw IOException("Invalid model API URL")
        val catalog = if (provider == ModelProviderPreset.OPENCODE_GO) {
            "https://opencode.ai/inference/go/v1/models".toHttpUrl()
        } else {
            base.modelEndpoint("models")
        }
        return client.readModelResponse(Request.Builder().url(catalog).apply {
            modelAuthorization(protocol, apiKey, catalog.host)
            header("Accept", "application/json")
        }.build()) { response ->
            if (!response.isSuccessful) throw ModelProviderHttpError(response.code)
            parseModelCatalog(parseModelJsonObject(response.boundedModelBody()), provider, base, protocol)
        }
    }
}

internal fun modelBaseUrl(value: String): HttpUrl? = value.trim().toHttpUrlOrNull()?.takeIf {
    it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
}

internal fun HttpUrl.modelEndpoint(path: String): HttpUrl = newBuilder().apply {
    if (pathSegments.last().isEmpty()) removePathSegment(pathSegments.lastIndex)
    addPathSegments(path)
}.build()

internal fun Request.Builder.modelAuthorization(protocol: ModelApiProtocol, key: String, host: String) {
    if (protocol == ModelApiProtocol.ANTHROPIC_MESSAGES) header("anthropic-version", "2023-06-01")
    if (key.isBlank()) return
    if (protocol == ModelApiProtocol.ANTHROPIC_MESSAGES && host != "opencode.ai") header("x-api-key", key)
    else header("Authorization", "Bearer $key")
}

internal fun parseModelCatalog(
    root: JsonObject,
    provider: ModelProviderPreset,
    base: HttpUrl,
    protocol: ModelApiProtocol
): List<CatalogModel> {
    val models = root.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
        ?: throw IOException("Invalid model catalog")
    return models.mapNotNull { entry ->
        val item = entry.objectOrNull() ?: return@mapNotNull null
        val id = item.modelString("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        if (item.modelString("type") in NON_CHAT_TYPES) return@mapNotNull null
        val output = item.objectField("architecture")?.get("output_modalities")
        if (output?.isJsonArray == true && output.asJsonArray.none { it.isJsonPrimitive && it.asString == "text" }) {
            return@mapNotNull null
        }
        val label = item.modelString("display_name") ?: item.modelString("name") ?: id
        if (provider == ModelProviderPreset.OPENCODE_GO) {
            val endpoint = item.objectField("api") ?: return@mapNotNull null
            return@mapNotNull openCodeModel(id, label, endpoint)
        }
        CatalogModel(id, label, base.toString().trimEnd('/'), protocol)
    }.distinctBy { it.id }.sortedBy { it.id.lowercase() }
}

private val NON_CHAT_TYPES = setOf("embedding", "embeddings", "rerank", "image", "audio", "moderation")

private fun openCodeModel(id: String, label: String, api: JsonObject): CatalogModel? {
    val protocols = listOf(
        "chat-completions" to ModelApiProtocol.CHAT_COMPLETIONS,
        "responses" to ModelApiProtocol.RESPONSES,
        "messages" to ModelApiProtocol.ANTHROPIC_MESSAGES
    )
    for ((name, protocol) in protocols) {
        val url = api.objectField(name)?.modelString("base_url")?.let(::modelBaseUrl) ?: continue
        if (!url.isHttps || url.host != "opencode.ai" || url.port != 443 ||
            !url.encodedPath.startsWith("/inference/go/")) continue
        return CatalogModel(id, label, url.toString().trimEnd('/'), protocol)
    }
    return null
}

internal fun JsonElement?.objectOrNull(): JsonObject? = this?.takeIf { it.isJsonObject }?.asJsonObject
internal fun JsonObject.objectField(name: String): JsonObject? = get(name).objectOrNull()
internal fun JsonObject.modelString(name: String): String? = get(name)
    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

internal fun Response.boundedModelBody(limit: Long = 4L * 1024 * 1024): String {
    val source = body?.source() ?: throw IOException("Missing model response body")
    if (source.request(limit + 1)) throw IOException("Model response is too large")
    return source.readUtf8()
}

internal suspend fun <T> OkHttpClient.readModelResponse(request: Request, read: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val call = newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use(read) })
            }
        })
    }
