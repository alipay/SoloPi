package com.alipay.pi.skill

import android.content.Context
import com.alipay.pi.service.permission.CapabilityPermission
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal fun ToolResult.requiring(permission: CapabilityPermission): ToolResult {
    val result = runCatching { JsonParser.parseString(content).asJsonObject }.getOrNull()
        ?: JsonObject().apply { addProperty("message", content) }
    result.addProperty("success", false)
    result.addProperty("required_permission", permission.key)
    result.addProperty("retryable", false)
    return copy(content = result.toString(), isError = true, requiredPermission = permission)
}

internal fun ToolResult.requiringIfMissing(permission: CapabilityPermission, context: Context): ToolResult =
    if (permission.supported && !permission.isGranted(context)) requiring(permission) else this

/** Carries a blocked replay step to its interactive caller after replay releases the device. */
internal class ReplayPermissionRequirement : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReplayPermissionRequirement>

    private val firstMissing = AtomicReference<CapabilityPermission?>()
    val permission: CapabilityPermission? get() = firstMissing.get()

    fun record(permission: CapabilityPermission) {
        firstMissing.compareAndSet(null, permission)
    }
}
