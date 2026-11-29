package com.alipay.pi.testing

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

/** Probe only: compare other-UID public API visibility and system summary updates. */
@RunWith(AndroidJUnit4::class)
class NetworkStatsProbeInstrumentedTest {
    @Suppress("DEPRECATION")
    @Test fun observeOtherUidStatistics() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uid = context.packageManager.getApplicationInfo("com.alipay.pi.test", 0).uid
        val manager = context.getSystemService(NetworkStatsManager::class.java)
        var rx = 0L
        var tx = 0L
        var buckets = 0
        try {
            for (type in listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
                manager.querySummary(type, null, 0, System.currentTimeMillis()).use { stats ->
                    val bucket = NetworkStats.Bucket()
                    while (stats.hasNextBucket() && buckets < 100_000) {
                        stats.getNextBucket(bucket)
                        if (bucket.uid == uid) { rx += bucket.rxBytes; tx += bucket.txBytes }
                        buckets++
                    }
                }
            }
            Log.i("NetworkStatsProbe", "uid=$uid direct=${TrafficStats.getUidRxBytes(uid)} summaryRx=$rx summaryTx=$tx buckets=$buckets")
        } catch (_: SecurityException) { Log.i("NetworkStatsProbe", "DENIED uid=$uid direct=${TrafficStats.getUidRxBytes(uid)}") }
    }
}
