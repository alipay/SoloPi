package com.alipay.pi.testing

import com.alipay.pi.service.adb.AdbManager
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.stream.AdbStream
import java.io.Closeable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keeps sampling reads apart from the ADB connection serving device controls. */
internal class LocalPerformanceAdb(private val adb: AdbManager) :
    AbstractCoroutineContextElement(Key), Closeable {
    companion object Key : CoroutineContext.Key<LocalPerformanceAdb> {
        private const val TIMEOUT_MS = 3_000
    }

    private var transport: Kadb? = null
    var endpoint: AdbManager.LocalEndpoint? = null
        private set

    suspend fun refresh(): Boolean {
        val current = adb.localSamplingEndpoint()
        if (current == endpoint && (current == null || transport != null)) return false
        close()
        endpoint = current
        transport = current?.address?.let {
            Kadb.create(it.host, it.port, connectTimeout = TIMEOUT_MS, socketTimeout = TIMEOUT_MS)
        }
        return true
    }

    suspend fun shell(command: String): String? {
        val device = transport ?: return null
        return withContext(Dispatchers.IO) {
            try {
                device.shell(command).takeIf { it.exitCode == 0 }?.allOutput
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                close()
                null
            }
        }
    }

    suspend fun open(command: String): AdbStream = withContext(Dispatchers.IO) {
        val device = checkNotNull(transport)
        device.open("exec:$command")
    }

    override fun close() {
        val device = transport
        transport = null
        endpoint = null
        runCatching { device?.close() }
    }
}
