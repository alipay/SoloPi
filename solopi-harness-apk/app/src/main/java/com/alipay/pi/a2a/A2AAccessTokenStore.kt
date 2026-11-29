package com.alipay.pi.a2a

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class A2AAccessTokenStore @Inject constructor() {
    private val tokens = ConcurrentHashMap<String, AccessToken>()

    fun put(
        agentId: String,
        token: String,
        issuedAtEpochMs: Long,
        expiresAtEpochMs: Long,
        scopes: Set<String>
    ) {
        require(agentId.isNotBlank() && token.isNotBlank()) { "Agent and token are required" }
        require(expiresAtEpochMs > issuedAtEpochMs) { "Token expiry must follow issuance" }
        tokens[agentId] = AccessToken(token, issuedAtEpochMs, expiresAtEpochMs, scopes.toSet())
    }

    fun get(agentId: String, requiredScope: String, nowEpochMs: Long = System.currentTimeMillis()): String? {
        val current = tokens[agentId] ?: return null
        val lifetime = current.expiresAtEpochMs - current.issuedAtEpochMs
        val refreshWindow = lifetime / 5L
        if (nowEpochMs < current.issuedAtEpochMs ||
            nowEpochMs >= current.expiresAtEpochMs - refreshWindow ||
            requiredScope !in current.scopes
        ) {
            return null
        }
        return current.value
    }

    fun remove(agentId: String) {
        tokens.remove(agentId)
    }

    fun clear() {
        tokens.clear()
    }

    private data class AccessToken(
        val value: String,
        val issuedAtEpochMs: Long,
        val expiresAtEpochMs: Long,
        val scopes: Set<String>
    )
}
