package com.alipay.pi.service.notification

import com.alipay.pi.BuildConfig
import com.google.gson.JsonObject
import java.util.UUID

/** Content-free process-local wake signal. No notification identity or content is retained. */
internal class AgentNotificationWakeCounter(private val allowFixtures: Boolean) {
    private var connected = false
    private var epoch = UUID.randomUUID().toString()
    private var sequence = 0L

    @Synchronized fun connected() { epoch = UUID.randomUUID().toString(); sequence = 0; connected = true }
    @Synchronized fun disconnected() { connected = false; epoch = UUID.randomUUID().toString(); sequence = 0 }
    @Synchronized fun posted(packageName: String?) {
        if (!connected || (packageName != "com.tencent.mm" &&
                !(allowFixtures && packageName in setOf("com.solopi.fastpath.demo", "com.solopi.fastpath.replyfixture")))) return
        if (sequence == Long.MAX_VALUE) { epoch = UUID.randomUUID().toString(); sequence = 0 }
        sequence++
    }
    @Synchronized fun snapshot() = JsonObject().apply {
        addProperty("available", connected); addProperty("epoch", epoch); addProperty("sequence", sequence)
    }
}

internal object AgentNotificationWake {
    val counter = AgentNotificationWakeCounter(BuildConfig.DEBUG)
}
