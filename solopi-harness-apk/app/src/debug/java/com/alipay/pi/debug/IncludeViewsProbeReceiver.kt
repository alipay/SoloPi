package com.alipay.pi.debug

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.google.gson.JsonObject

internal class IncludeViewsProbeController(
    private val readFlags: () -> Int?,
    private val writeFlags: (Int) -> Boolean,
) {
    private var previousBit: Boolean? = null
    private val bit = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS

    fun start(): String {
        if (previousBit != null) return "already_active"
        val flags = readFlags() ?: return "service_unavailable"
        previousBit = flags and bit != 0
        return if (writeFlags(flags or bit) && readFlags()?.and(bit) == bit) "active" else "enable_unconfirmed"
    }

    fun stop(): String {
        val original = previousBit ?: return "not_active"
        val flags = readFlags() ?: return "restore_unavailable"
        val restored = if (original) flags or bit else flags and bit.inv()
        if (!writeFlags(restored)) return "restore_unconfirmed"
        val actual = readFlags() ?: return "restore_unconfirmed"
        if ((actual and bit != 0) != original) return "restore_unconfirmed"
        previousBit = null
        return "restored"
    }

    fun status(): String = if (previousBit == null) "inactive" else "active_or_unconfirmed"

    fun observedEnabled(): Boolean? = readFlags()?.let { it and bit != 0 }
}

/** Temporary diagnostic for the isolated debug package; no screen data is returned. */
class IncludeViewsProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.packageName != "com.alipay.pi.isolated" ||
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0 ||
            intent.action != ACTION) {
            resultCode = 1
            resultData = response("invalid_request")
            return
        }
        val status = when (intent.getStringExtra("command")) {
            "start" -> {
                if (controller.status() != "inactive") "already_active"
                else {
                    handler.postDelayed(expire, DURATION_MS)
                    controller.start().also { if (it == "service_unavailable") handler.removeCallbacks(expire) }
                }
            }
            "stop" -> controller.stop().also { if (it == "restored" || it == "not_active") handler.removeCallbacks(expire) }
            "status" -> controller.status()
            else -> "invalid_request"
        }
        resultCode = if (status in setOf("active", "restored", "inactive", "not_active")) 0 else 1
        resultData = response(status)
    }

    private fun response(status: String): String = JsonObject().apply {
        addProperty("status", status)
        if (status != "invalid_request") controller.observedEnabled()?.let { addProperty("include_views", it) }
    }.toString()

    private companion object {
        const val ACTION = "com.alipay.pi.DEBUG_INCLUDE_VIEWS"
        const val DURATION_MS = 180_000L
        val handler = Handler(Looper.getMainLooper())
        val controller = IncludeViewsProbeController(
            readFlags = { AccessibilityCoreService.instance?.serviceInfo?.flags },
            writeFlags = { flags ->
                runCatching {
                    val service = requireNotNull(AccessibilityCoreService.instance)
                    val info = requireNotNull(service.serviceInfo)
                    info.flags = flags
                    service.serviceInfo = info
                }.isSuccess
            },
        )
        val expire = object : Runnable {
            override fun run() {
                if (controller.stop() in setOf("restore_unavailable", "restore_unconfirmed")) {
                    handler.postDelayed(this, 2_000L)
                }
            }
        }
    }
}
