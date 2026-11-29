package com.alipay.pi.memory

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Immutable owner of memory operations within one agent execution. */
class MemoryAgentContext(
    val agentId: String,
    val includeSharedLegacy: Boolean = false
) : AbstractCoroutineContextElement(Key) {
    init { require(agentId.isNotBlank()) }

    companion object Key : CoroutineContext.Key<MemoryAgentContext>
}

internal suspend fun currentMemoryAgentId(): String =
    coroutineContext[MemoryAgentContext]?.agentId ?: "default"

internal suspend fun shouldIncludeSharedLegacy(): Boolean =
    coroutineContext[MemoryAgentContext]?.includeSharedLegacy == true
