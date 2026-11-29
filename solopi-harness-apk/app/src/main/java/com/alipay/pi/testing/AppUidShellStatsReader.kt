package com.alipay.pi.testing

import com.alipay.pi.service.adb.AdbManager
import com.flyfishxu.kadb.stream.AdbStream
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Reads only a selected UID from the local system's optional live UID counter table. */
internal class AppUidShellStatsReader(
    private val adb: AdbManager,
    private val openStream: suspend (String) -> AdbStream = adb::openLocalHelperStream
) : Closeable {
    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "uid-shell-stats").apply { isDaemon = true } })

    suspend fun read(uid: Int): AppUidNetworkStats.Counters? {
        if (uid <= 0 || !adb.isLocalConnected) return null
        // Code security: UID is an integer from PackageManager; the shell emits only that UID's validated row.
        val command = "dumpsys netstats 2>/dev/null | awk 'BEGIN { u=$uid } " +
            "/^  mAppUidStatsMap:\$/ { sections++; active=1; next } active && /^  m[^ :]+:/ { active=0; ended=1 } " +
            "active && NF==5 && \$1 ~ /^[0-9]+\$/ && \$1==u && \$2 ~ /^[0-9]+\$/ && \$4 ~ /^[0-9]+\$/ " +
            "{ count++; row=\"STAT \" \$1 \" \" \$2 \" \" \$4 } END { if (sections==1 && ended && count==1) print row }'"
        return try {
            withTimeoutOrNull(4_000) {
                openStream(command).use { stream ->
                    val line = withContext(Dispatchers.IO) {
                        val read = executor.submit<String> { stream.source.readUtf8LineStrict(128) }
                        try { read.get(3, TimeUnit.SECONDS) } finally { read.cancel(true); executor.purge() }
                    }
                    AppUidRealtimeReader.parse(line, uid)
                }
            }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
    }

    override fun close() { executor.shutdownNow() }
}
