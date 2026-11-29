package com.alipay.pi.service.adb

import com.alipay.pi.data.model.AdbEndpoint

/** Owned by AdbManager's mutex; this preference never persists a debugging endpoint. */
internal class AdbReconnectPreference {
    private var configured: AdbEndpoint? = null
    private var manual: AdbEndpoint? = null
    var revision: Long = 0
        private set

    fun configure(endpoint: AdbEndpoint) {
        if (configured != endpoint) {
            if (configured != null) { manual = null; revision++ }
            configured = endpoint
        }
    }

    fun recordManual(endpoint: AdbEndpoint, startedRevision: Long) {
        if (startedRevision == revision) manual = endpoint.takeIf { it.host in setOf("localhost", "127.0.0.1", "::1") }
    }

    fun clear() { manual = null; revision++ }
    fun selected(): AdbEndpoint? = manual ?: configured
}
