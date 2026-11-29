package com.alipay.pi.testing

import android.annotation.SuppressLint
import android.net.TrafficStats
import android.os.Build
import android.os.IBinder
import android.os.Process
import java.io.IOException

/** Runs under the selected debuggable app UID; reads no application data. */
internal object AppUidTrafficProbeMain {
    @JvmStatic fun main(args: Array<String>) {
        val expectedUid = args.singleOrNull()?.toIntOrNull()?.takeIf { it > 0 } ?: return
        // Code security: a run-as failure or wrong-user target must never expose another UID.
        if (Process.myUid() != expectedUid) return
        println("READY $expectedUid")
        System.out.flush()
        repeat(100_000) {
            // The ADB PTY can report EIO when its reader closes at the end of a sampling phase.
            val request = try { LiveInputHelperMain.readLineBounded(System.`in`) } catch (_: IOException) { return }
            if (request != "GET") return
            val counters = runCatching { ownCounters(expectedUid) }.getOrNull() ?: return
            if (counters.rx < 0 || counters.tx < 0) return
            println("STAT $expectedUid ${counters.rx} ${counters.tx}")
            System.out.flush()
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun ownCounters(uid: Int): AppUidNetworkStats.Counters? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return AppUidNetworkStats.Counters(TrafficStats.getUidRxBytes(uid), TrafficStats.getUidTxBytes(uid))
        }
        // Standalone app_process has no application Context to initialize TrafficStats on Android 13+.
        // The system service independently enforces that the requested UID equals the calling UID.
        val serviceManager = Class.forName("android.os.ServiceManager")
        val binder = serviceManager.getMethod("getService", String::class.java).invoke(null, "netstats") as IBinder
        val stub = Class.forName("android.net.INetworkStatsService\$Stub")
        val service = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
        val api = Class.forName("android.net.INetworkStatsService")
        val bundled = try {
            api.getMethod("getUidStats", Integer.TYPE)
        } catch (_: NoSuchMethodException) {
            null
        }
        if (bundled != null) {
            val stats = bundled.invoke(service, uid) ?: return null
            return AppUidNetworkStats.Counters(
                stats.javaClass.getField("rxBytes").getLong(stats),
                stats.javaClass.getField("txBytes").getLong(stats)
            )
        }
        val get = api.getMethod("getUidStats", Integer.TYPE, Integer.TYPE)
        return AppUidNetworkStats.Counters(get.invoke(service, uid, 0) as Long, get.invoke(service, uid, 2) as Long)
    }
}
