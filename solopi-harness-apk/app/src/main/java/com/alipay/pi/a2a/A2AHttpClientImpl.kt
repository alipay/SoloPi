package com.alipay.pi.a2a

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Bounded JSON-RPC transport used for remote A2A task/send and task/get calls. */
@Singleton
class A2AHttpClientImpl @Inject constructor(
    private val gson: Gson,
    private val endpointRepository: A2AEndpointRepository,
    private val httpExecutor: A2AHttpExecutor
) : A2AHttpClient {
    companion object {
        private const val TAG = "A2A.HttpClient"
        private const val JSON_RPC = "2.0"
        private const val MAX_POLLS = 20
        private const val POLL_DELAY_MS = 1_500L
        private const val TOTAL_TIMEOUT_MS = 60_000L
        private const val SCOPE_SEND = "task:send"
        private const val SCOPE_GET = "task:get"
    }

    override suspend fun sendTask(card: A2AAgentCard, task: A2ATask): A2ATaskResult {
        return try {
            withTimeout(TOTAL_TIMEOUT_MS) {
                val endpoint = card.endpoint
                    ?: throw A2AProtocolException()
                val normalizedEndpoint = A2ASecurityPolicy.validateEndpoint(
                    endpoint,
                    com.alipay.pi.BuildConfig.DEBUG
                )
                val config = endpointRepository.findByEndpoint(normalizedEndpoint)
                val headers = config?.headers.orEmpty()

                var remoteTask = rpcSend(card.id, normalizedEndpoint, headers, task)
                var polls = 0
                while (!A2ATaskStatus.isTerminal(remoteTask.status) && polls < MAX_POLLS) {
                    if (remoteTask.id.isBlank()) throw A2AProtocolException()
                    polls++
                    delay(POLL_DELAY_MS)
                    remoteTask = rpcGet(card.id, normalizedEndpoint, headers, remoteTask.id)
                }
                if (!A2ATaskStatus.isTerminal(remoteTask.status)) throw A2AProtocolException()
                assembleResult(remoteTask)
            }
        } catch (_: TimeoutCancellationException) {
            failure(card.id, A2ASecurityPolicy.NETWORK_ERROR, "timeout")
        } catch (error: CancellationException) {
            throw error
        } catch (error: A2ASecurityException) {
            failure(card.id, error.errorCode, error.javaClass.simpleName)
        } catch (error: IOException) {
            val code = if (error is A2AProtocolException) {
                A2ASecurityPolicy.PROTOCOL_ERROR
            } else {
                A2ASecurityPolicy.NETWORK_ERROR
            }
            failure(card.id, code, error.javaClass.simpleName)
        } catch (error: Exception) {
            failure(card.id, A2ASecurityPolicy.PROTOCOL_ERROR, error.javaClass.simpleName)
        }
    }

    private suspend fun rpcSend(
        agentId: String,
        endpoint: String,
        headers: Map<String, String>,
        task: A2ATask
    ): RemoteTask {
        val requestId = UUID.randomUUID().toString()
        val body = JsonObject().apply {
            addProperty("jsonrpc", JSON_RPC)
            addProperty("method", "task/send")
            add("params", JsonObject().apply { add("task", gson.toJsonTree(task)) })
            addProperty("id", requestId)
        }
        val response = httpExecutor.postJson(
            agentId = agentId,
            url = endpoint,
            headers = headers,
            requiredScope = SCOPE_SEND,
            requestId = requestId,
            json = body.toString()
        )
        return extractTask(response, requestId)
    }

    private suspend fun rpcGet(
        agentId: String,
        endpoint: String,
        headers: Map<String, String>,
        taskId: String
    ): RemoteTask {
        val requestId = UUID.randomUUID().toString()
        val body = JsonObject().apply {
            addProperty("jsonrpc", JSON_RPC)
            addProperty("method", "task/get")
            add("params", JsonObject().apply { addProperty("id", taskId) })
            addProperty("id", requestId)
        }
        val response = httpExecutor.postJson(
            agentId = agentId,
            url = endpoint,
            headers = headers,
            requiredScope = SCOPE_GET,
            requestId = requestId,
            json = body.toString()
        )
        return extractTask(response, requestId)
    }

    private fun extractTask(raw: String, expectedRequestId: String): RemoteTask {
        val root = runCatching { JsonParser.parseString(raw).asJsonObject }
            .getOrElse { throw A2AProtocolException() }
        if (root.get("jsonrpc")?.asString != JSON_RPC ||
            root.get("id")?.asString != expectedRequestId ||
            root.has("error")
        ) {
            throw A2AProtocolException()
        }
        val result = root.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw A2AProtocolException()
        val task = result.get("task")?.takeIf { it.isJsonObject }?.asJsonObject ?: result
        return runCatching {
            RemoteTask(
                id = task.get("id")?.asString.orEmpty(),
                status = task.get("status")?.asString ?: throw A2AProtocolException(),
                content = task.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: task.get("artifacts")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("content")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: ""
            )
        }.getOrElse { throw A2AProtocolException() }
    }

    private fun assembleResult(task: RemoteTask): A2ATaskResult = when (task.status) {
        A2ATaskStatus.COMPLETED -> A2ATaskResult.ok(task.content.ifBlank { "completed" })
        A2ATaskStatus.FAILED, A2ATaskStatus.CANCELED ->
            A2ATaskResult.fail(A2ASecurityPolicy.PROTOCOL_ERROR)
        else -> A2ATaskResult.fail(A2ASecurityPolicy.PROTOCOL_ERROR)
    }

    private fun failure(agentId: String, code: String, reason: String): A2ATaskResult {
        Log.w(TAG, "A2A request failed agentId=$agentId code=$code reason=$reason")
        return A2ATaskResult.fail(code)
    }

    private data class RemoteTask(
        val id: String,
        val status: String,
        val content: String
    )
}
