package com.alipay.pi.a2a

import android.util.Log
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central registry for A2A agents and the single entry point for sending a task to any agent.
 *
 * Routing rule ([resolve]): if the receiver is a registered LOCAL handler, invoke it directly on a
 * background dispatcher (fast, in-process); otherwise treat it as a REMOTE agent and route through
 * the [A2AHttpClient] (added in M10 — until then remote sends fail fast with a clear error so local
 * orchestration is never blocked).
 *
 * Agent cards live here (not just handlers) so remote agents and local specialists both have a
 * discoverable identity. [registerRemote] lets M10's endpoint config register external agents
 * (e.g. the PC agent) at runtime.
 */
@Singleton
class A2ARegistry @Inject constructor() {

    companion object {
        private const val TAG = "A2ARegistry"
        private const val REMOTE_NOT_WIRED = "remote agent client not connected yet (M10)"
    }

    private val localHandlers = ConcurrentHashMap<String, A2ATaskHandler>()
    private val cards = ConcurrentHashMap<String, A2AAgentCard>()
    // Remote HttpClient — injected/assigned in M10. null until endpoints are configured.
    @Volatile private var httpClient: A2AHttpClient? = null

    /** Register a local in-process specialist. Idempotent on [A2ATaskHandler.agentId]. */
    fun register(handler: A2ATaskHandler) {
        localHandlers[handler.agentId] = handler
        cards[handler.agentId] = handler.card
        Log.i(TAG, "registered local agent: ${handler.agentId} (${handler.card.role})")
    }

    /** Register a remote agent card (e.g. a PC agent reached over HTTP). No local handler. */
    fun registerRemote(card: A2AAgentCard) {
        require(!card.isLocal) { "registerRemote expects isLocal=false: ${card.id}" }
        cards[card.id] = card
        Log.i(TAG, "registered remote agent: ${card.id} @ ${card.endpoint}")
    }

    /** Remove a remote agent card by id. Used when an endpoint config is deleted. */
    fun unregisterRemote(agentId: String) {
        if (cards.remove(agentId) != null && !localHandlers.containsKey(agentId)) {
            Log.i(TAG, "unregistered remote agent: $agentId")
        }
    }

    /** Wire the remote HTTP client (M10). Without it, remote sends fail fast. */
    fun setHttpClient(client: A2AHttpClient?) {
        httpClient = client
    }

    fun listAgents(): List<A2AAgentCard> = cards.values.sortedBy { it.role }
    fun getCard(agentId: String): A2AAgentCard? = cards[agentId]
    fun isLocal(agentId: String): Boolean = localHandlers.containsKey(agentId)

    /**
     * Pick the best receiver for [capability]. Prefers a local handler that declares it; falls back
     * to any (remote) card with the capability. Null if none match.
     */
    fun resolveByCapability(capability: String): String? {
        localHandlers.values.firstOrNull { it.card.supports(capability) }?.let { return it.agentId }
        return cards.values.firstOrNull { it.supports(capability) }?.id
    }

    /**
     * Send a task to [receiverId] and await its terminal result. Local agents run in-process;
     * remote agents go through [A2AHttpClient] when wired. Returns a FAILED result (never throws)
     * if the receiver is unknown or the remote path is unavailable — callers (Dispatcher) decide
     * whether to retry / degrade.
     */
    suspend fun sendTask(
        receiverId: String,
        senderId: String,
        intent: String,
        payload: JsonObject = JsonObject()
    ): A2ATaskResult = withContext(Dispatchers.IO) {
        val task = A2ATask(senderId = senderId, receiverId = receiverId, intent = intent, payload = payload)
        val handler = localHandlers[receiverId]
        if (handler != null) {
            return@withContext try {
                val r = handler.handle(task.withStatus(A2ATaskStatus.WORKING))
                if (r.success) r else r
            } catch (e: Exception) {
                Log.e(TAG, "local handler $receiverId threw", e)
                A2ATaskResult.fail("handler $receiverId error: ${e.message}")
            }
        }
        // Remote path.
        val card = cards[receiverId]
        if (card == null) return@withContext A2ATaskResult.fail("unknown agent: $receiverId")
        val client = httpClient
            ?: return@withContext A2ATaskResult.fail(REMOTE_NOT_WIRED + " : $receiverId")
        return@withContext try {
            client.sendTask(card, task)
        } catch (e: Exception) {
            Log.e(TAG, "remote $receiverId threw", e)
            A2ATaskResult.fail("remote $receiverId error: ${e.message}")
        }
    }
}
