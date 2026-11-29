package com.alipay.pi.a2a

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Binds the remote A2A layer into the [A2ARegistry] at startup:
 *  - installs [A2AHttpClientImpl] as the transport (so remote sends stop fast-failing with "M10 not
 *    wired"),
 *  - registers each persisted [A2AEndpointConfig] as a remote [A2AAgentCard] and keeps the registry
 *    in sync as the endpoint list changes.
 *
 * Constructed eagerly (like [A2ASpecialistRegistrar]) so the registry is ready before any sendTask.
 */
@Singleton
class A2ARemoteWiring @Inject constructor(
    private val registry: A2ARegistry,
    private val httpClientImpl: A2AHttpClientImpl,
    private val endpointRepository: A2AEndpointRepository
) {
    companion object { private const val TAG = "A2A.RemoteWiring" }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        registry.setHttpClient(httpClientImpl)
        // Sync remote cards whenever the endpoint list changes.
        endpointRepository.endpointsFlow.onEach { list ->
            // Clear+re-add: remove stale remote cards that are no longer in the endpoint list.
            // Local handlers are untouched (they use different ids).
            val currentIds = list.map { it.agentId }.toSet()
            registry.listAgents().filter { !it.isLocal && it.id !in currentIds }.forEach {
                registry.unregisterRemote(it.id)
            }
            // (Re-)register all current endpoints.
            list.forEach { cfg ->
                registry.registerRemote(
                    A2AAgentCard(
                        id = cfg.agentId,
                        name = cfg.name,
                        description = cfg.description.ifBlank {
                            if (cfg.role in A2ARole.REMOTE_ROLES) "Claude Code 桌面智能体" else "远程 Agent"
                        },
                        role = cfg.role,
                        capabilities = if (cfg.role in A2ARole.REMOTE_ROLES) {
                            listOf("chat", "code_review", "code_edit", "run_tests", "git_status", "continue_pr")
                        } else {
                            listOf("remote_task")
                        },
                        endpoint = cfg.url.removeSuffix("/"),
                        isLocal = false
                    )
                )
            }
            Log.i(TAG, "remote agents synced: ${list.size} (${list.joinToString { it.agentId }})")
        }.launchIn(scope)
    }
}
