package com.alipay.pi.testing

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Resettable metrics serialize only with their own reset; full snapshots lock both in fixed order. */
internal class PerformanceMetricCommitGates {
    private val network = Mutex()
    private val battery = Mutex()

    suspend fun <T> withMetric(metric: String, block: suspend () -> T): T = when (metric) {
        "Network" -> network.withLock { block() }
        "Battery" -> battery.withLock { block() }
        else -> block()
    }

    suspend fun <T> withSnapshot(block: suspend () -> T): T =
        network.withLock { battery.withLock { block() } }
}
