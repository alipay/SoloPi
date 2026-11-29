package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.service.adb.AdbManager
import com.flyfishxu.kadb.stream.AdbStream
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Bounded access to a persistent shell-owned foreground-activity probe. */
internal class LiveActivityProbe private constructor(private val stream: AdbStream) : Closeable {
    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "live-activity-probe").apply { isDaemon = true } }

    fun current(): String? = try {
        executor.submit<String?> {
            stream.sink.writeUtf8("GET\n").flush()
            stream.source.readUtf8LineStrict(80).takeIf { it.matches(Regex("^[0-9a-f]{64}$")) }
        }.get(1_500, TimeUnit.MILLISECONDS)
    } catch (_: Exception) { close(); null }

    override fun close() { runCatching { stream.close() }; executor.shutdownNow() }

    companion object {
        suspend fun open(context: Context, adb: AdbManager, target: String): LiveActivityProbe {
            val path = context.applicationInfo.sourceDir
            require(Regex("^/data/app/[A-Za-z0-9_+~=.\\-/]+/base\\.apk$").matches(path) && ".." !in path)
            require(target.length <= 255 && Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(target))
            val stream = adb.openLocalHelperStream("CLASSPATH='$path' app_process /system/bin com.alipay.pi.testing.LiveActivityProbeMain '$target'")
            val probe = LiveActivityProbe(stream)
            try {
                check(probe.executor.submit<String> { stream.source.readUtf8LineStrict(80) }.get(5, TimeUnit.SECONDS) == "READY")
                return probe
            } catch (error: Exception) { probe.close(); throw error }
        }
    }
}
