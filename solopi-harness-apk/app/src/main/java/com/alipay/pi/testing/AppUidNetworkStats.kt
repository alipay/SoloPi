package com.alipay.pi.testing

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Process

/** Optional, delayed system usage statistics. Values are scoped to a UID, not a process. */
internal object AppUidNetworkStats {
    data class Counters(val rx: Long, val tx: Long)
    /** An older system may block inside the platform service; keep the sample loop responsive. */
    fun poll(query: AsyncTrafficQuery<Counters>, context: Context, uid: Int, nowMs: Long): AsyncTrafficQuery.Result<Counters> =
        query.poll(uid, nowMs) { read(context.applicationContext, uid, nowMs) }

    fun hasUsageAccess(context: Context): Boolean = try {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) { false }

    @Suppress("DEPRECATION")
    fun read(context: Context, uid: Int, nowMs: Long): Counters? {
        if (uid < 0 || nowMs <= 0 || !hasUsageAccess(context)) return null
        val manager = context.getSystemService(NetworkStatsManager::class.java) ?: return null
        return try {
            var rx = 0L
            var tx = 0L
            var count = 0
            for (type in listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
                val stats = manager.querySummary(type, null, 0, nowMs) ?: return null
                stats.use {
                    val bucket = NetworkStats.Bucket()
                    while (stats.hasNextBucket()) {
                        if (++count > 100_000 || !stats.getNextBucket(bucket)) return null
                        if (bucket.uid == uid) {
                            if (bucket.rxBytes < 0 || bucket.txBytes < 0) return null
                            rx = Math.addExact(rx, bucket.rxBytes)
                            tx = Math.addExact(tx, bucket.txBytes)
                        }
                    }
                }
            }
            Counters(rx, tx)
        } catch (_: Exception) { null }
    }
}
