package com.alipay.pi.testing

import com.alipay.pi.data.model.ProcessPerformance

/** In-memory presentation of the same reset boundaries persisted by the sampling service. */
internal class PerformanceLiveResetStats {
    private class Counter {
        private var baseline: Long? = null
        private var previous: Long? = null
        private var broken = false
        var value: Long? = null
            private set

        fun update(raw: Long?) {
            if (raw == null || raw < 0) {
                if (previous != null) broken = true
                value = null
                return
            }
            if (broken) { value = null; return }
            if (previous?.let { raw < it } == true) { broken = true; value = null; return }
            previous = raw
            if (baseline == null) baseline = raw
            value = raw - requireNotNull(baseline)
        }

        fun clear() { baseline = null; previous = null; broken = false; value = null }
    }

    private class Average {
        private var count = 0L
        private var mean = 0.0
        var value: Double? = null
            private set
        fun update(raw: Float?) {
            val finite = raw?.takeIf(Float::isFinite) ?: run { value = null; return }
            count++
            mean += (finite.toDouble() - mean) / count
            value = mean
        }
        fun clear() { count = 0; mean = 0.0; value = null }
    }

    private val deviceRx = Counter()
    private val deviceTx = Counter()
    private val appRx = Counter()
    private val appTx = Counter()
    private val wlan = mutableMapOf<Pair<Int, String>, Pair<Counter, Counter>>()
    private val current = Average()
    private val power = Average()
    val deviceRxBytes get() = deviceRx.value
    val deviceTxBytes get() = deviceTx.value
    val appRxBytes get() = appRx.value
    val appTxBytes get() = appTx.value
    val averageCurrentMa get() = current.value
    val averagePowerMw get() = power.value

    fun wlanKb(process: ProcessPerformance): Pair<Float?, Float?> {
        val totals = wlan[process.pid to process.name]
        return totals?.first?.value?.div(1024f) to totals?.second?.value?.div(1024f)
    }

    fun update(snapshot: PerformanceCollector.Snapshot, items: Set<String>) {
        if ("Network" in items) {
            deviceRx.update(snapshot.deviceRxBytes); deviceTx.update(snapshot.deviceTxBytes)
            appRx.update(snapshot.appUidRxBytes); appTx.update(snapshot.appUidTxBytes)
            val processes = snapshot.processes.orEmpty()
            wlan.keys.retainAll(processes.mapTo(mutableSetOf()) { it.pid to it.name })
            fun bytes(kb: Float?) = kb?.takeIf { it.isFinite() && it >= 0f }?.let { (it.toDouble() * 1024.0).toLong() }
            for (process in processes) {
                val totals = wlan.getOrPut(process.pid to process.name) { Counter() to Counter() }
                totals.first.update(bytes(process.wlanNamespaceRxKb))
                totals.second.update(bytes(process.wlanNamespaceTxKb))
            }
        }
        if ("Battery" in items) {
            current.update(snapshot.batteryCurrentMa); power.update(snapshot.batteryPowerMw)
        }
    }

    fun reset(metric: String) {
        when (metric) {
            "Network" -> { deviceRx.clear(); deviceTx.clear(); appRx.clear(); appTx.clear(); wlan.clear() }
            "Battery" -> { current.clear(); power.clear() }
            else -> error("Unsupported reset metric")
        }
    }
}
