package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.service.adb.AdbManager
import com.flyfishxu.kadb.stream.AdbStream
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Reads only the selected debuggable package's own UID through explicitly local ADB. */
internal class AppUidRealtimeReader(
    private val context: Context,
    private val adb: AdbManager,
    private val openStream: suspend (String) -> AdbStream = adb::openLocalHelperStream
) : Closeable {
    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "uid-traffic-probe").apply { isDaemon = true } }
    private var stream: AdbStream? = null
    private var boundPackage: String? = null
    private var boundUid: Int? = null

    suspend fun read(packageName: String, uid: Int): AppUidNetworkStats.Counters? {
        if (!adb.isLocalConnected || uid <= 0 || packageName.length > 255 || !PACKAGE.matches(packageName)) return null
        val path = context.applicationInfo.sourceDir
        if (!APK.matches(path) || ".." in path) return null
        // Code security: all shell arguments have fixed or validated syntax; run-as enforces debuggability.
        val command = "run-as '$packageName' /system/bin/env 'CLASSPATH=$path' /system/bin/app_process /system/bin com.alipay.pi.testing.AppUidTrafficProbeMain $uid"
        return try {
            withTimeoutOrNull(4_000L) {
                if (boundPackage != packageName || boundUid != uid) disconnect()
                val active = stream ?: openStream(command).also {
                    stream = it
                    boundPackage = packageName
                    boundUid = uid
                    val ready = withContext(Dispatchers.IO) { executor.submit<String> { it.source.readUtf8LineStrict(80) }.get(3, TimeUnit.SECONDS) }
                    check(ready == "READY $uid")
                }
                val line = withContext(Dispatchers.IO) {
                    executor.submit<String> {
                        active.sink.writeUtf8("GET\n").flush()
                        active.source.readUtf8LineStrict(128)
                    }.get(3, TimeUnit.SECONDS)
                }
                parse(line, uid) ?: error("UID traffic probe returned an invalid result")
            }.also { if (it == null) disconnect() }
        } catch (error: CancellationException) { disconnect(); throw error } catch (_: Exception) { disconnect(); null }
    }

    fun disconnect() {
        runCatching { stream?.close() }
        stream = null
        boundPackage = null
        boundUid = null
    }

    override fun close() { disconnect(); executor.shutdownNow() }

    companion object {
        private val PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
        private val APK = Regex("^/data/app/[A-Za-z0-9_+~=.\\-/]+/base\\.apk$")
        private val RESPONSE = Regex("^STAT ([0-9]{1,10}) ([0-9]{1,19}) ([0-9]{1,19})$")

        internal fun parse(line: String, expectedUid: Int): AppUidNetworkStats.Counters? {
            val match = RESPONSE.matchEntire(line) ?: return null
            if (match.groupValues[1].toIntOrNull() != expectedUid) return null
            val rx = match.groupValues[2].toLongOrNull() ?: return null
            val tx = match.groupValues[3].toLongOrNull() ?: return null
            return AppUidNetworkStats.Counters(rx, tx)
        }
    }
}
