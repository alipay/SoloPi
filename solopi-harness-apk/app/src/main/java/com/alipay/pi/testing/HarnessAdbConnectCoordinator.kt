package com.alipay.pi.testing

import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal interface HarnessAdbConnector {
    val connected: Boolean
    val local: Boolean
    suspend fun connectConfigured(): Boolean
}

internal data class HarnessAdbReceipt(
    val requestId: String,
    val state: String,
    val connected: Boolean,
    val local: Boolean,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val errorCode: String? = null,
    val userActionRequired: Boolean = false,
    val cleanupPending: Boolean = false,
    val connectionMayFinishLater: Boolean = false
)

/** Tracks source-compatible connect requests without owning or closing shared ADB transports. */
@Singleton
class HarnessAdbConnectCoordinator internal constructor(
    private val connector: HarnessAdbConnector,
    private val scope: CoroutineScope,
    private val timeoutMs: Long
) {
    @Inject constructor(adb: AdbManager, settings: SoloPiSettingsRepository) : this(
        object : HarnessAdbConnector {
            override val connected: Boolean get() = adb.isConnected
            override val local: Boolean get() = adb.isLocalConnected
            override suspend fun connectConfigured(): Boolean {
                val endpoint = AdbEndpoint.parse(settings.settingsFlow.first().adbServer)
                // The configured endpoint is the only destination; an existing transport is never replaced.
                adb.connectIfDisconnected(endpoint.host, endpoint.port)
                if (adb.connectionState.value is AdbConnectionState.Connecting) {
                    adb.connectionState.first { it !is AdbConnectionState.Connecting }
                }
                return adb.isConnected
            }
        }, CoroutineScope(SupervisorJob() + Dispatchers.IO), 15_000L
    )

    private val lock = Any()
    private val receipts = LinkedHashMap<String, HarnessAdbReceipt>(16, 0.75f, true)
    private var activeId: String? = null

    internal fun start(id: String): HarnessAdbReceipt = synchronized(lock) {
        receipts[id]?.let { return@synchronized it }
        val now = System.currentTimeMillis()
        if (connector.connected) {
            return@synchronized remember(HarnessAdbReceipt(id, "connected", true, connector.local, now, now))
        }
        if (activeId != null) {
            return@synchronized remember(HarnessAdbReceipt(id, "failed", false, false, now, now,
                errorCode = "adb_connection_busy"))
        }
        activeId = id
        val started = remember(HarnessAdbReceipt(id, "connecting", false, false, now))
        val timer = scope.launch {
            delay(timeoutMs)
            synchronized(lock) {
                val current = receipts[id]
                if (activeId == id && current?.state == "connecting") {
                    remember(current.copy(state = "failed", finishedAt = System.currentTimeMillis(),
                        errorCode = "adb_connection_timeout", userActionRequired = true,
                        cleanupPending = true, connectionMayFinishLater = true))
                }
            }
        }
        scope.launch {
            val connected = try { connector.connectConfigured() } catch (_: Exception) { false }
            synchronized(lock) {
                if (activeId != id) return@synchronized
                val current = receipts[id]
                if (current != null && current.state == "connecting") {
                    remember(current.copy(state = if (connected) "connected" else "failed",
                        connected = connected, local = connected && connector.local,
                        finishedAt = System.currentTimeMillis(),
                        errorCode = if (connected) null else "adb_connection_failed",
                        userActionRequired = !connected))
                } else if (current != null && current.cleanupPending) {
                    // Do not change a terminal timeout when the underlying attempt finishes late.
                    remember(current.copy(cleanupPending = false))
                }
                activeId = null
                trim()
            }
            timer.cancel()
        }
        started
    }

    internal fun status(id: String): HarnessAdbReceipt? = synchronized(lock) { receipts[id] }

    private fun remember(receipt: HarnessAdbReceipt): HarnessAdbReceipt {
        receipts[receipt.requestId] = receipt
        trim()
        return receipt
    }

    private fun trim() {
        while (receipts.size > 16) {
            val key = receipts.keys.firstOrNull { it != activeId } ?: break
            receipts.remove(key)
        }
    }
}
