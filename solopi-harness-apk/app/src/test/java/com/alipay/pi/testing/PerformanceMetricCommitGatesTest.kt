package com.alipay.pi.testing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PerformanceMetricCommitGatesTest {
    @Test fun resetWaitsForItsOwnSampleButOtherMetricsContinue() = runBlocking {
        val gates = PerformanceMetricCommitGates()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sample = async { gates.withMetric("Network") { entered.complete(Unit); release.await() } }
        entered.await()
        val resetEntered = CompletableDeferred<Unit>()
        val resetStarted = CompletableDeferred<Unit>()
        val reset = async { resetStarted.complete(Unit); gates.withMetric("Network") { resetEntered.complete(Unit) } }
        resetStarted.await()
        withTimeout(1000) { gates.withMetric("CPU") { Unit }; gates.withMetric("Battery") { Unit } }
        assertFalse(resetEntered.isCompleted)
        release.complete(Unit)
        withTimeout(1000) { sample.await(); reset.await() }
        assertTrue(resetEntered.isCompleted)
    }

    @Test fun fullSnapshotWaitsForBothResettableMetrics() = runBlocking {
        val gates = PerformanceMetricCommitGates()
        val networkEntered = CompletableDeferred<Unit>()
        val batteryEntered = CompletableDeferred<Unit>()
        val releaseNetwork = CompletableDeferred<Unit>()
        val releaseBattery = CompletableDeferred<Unit>()
        val network = async { gates.withMetric("Network") { networkEntered.complete(Unit); releaseNetwork.await() } }
        val battery = async { gates.withMetric("Battery") { batteryEntered.complete(Unit); releaseBattery.await() } }
        networkEntered.await(); batteryEntered.await()
        val snapshotEntered = CompletableDeferred<Unit>()
        val snapshotStarted = CompletableDeferred<Unit>()
        val snapshot = async { snapshotStarted.complete(Unit); gates.withSnapshot { snapshotEntered.complete(Unit) } }
        snapshotStarted.await()
        releaseNetwork.complete(Unit)
        network.await()
        assertFalse(snapshotEntered.isCompleted)
        releaseBattery.complete(Unit)
        withTimeout(1000) { battery.await(); snapshot.await() }
        assertTrue(snapshotEntered.isCompleted)
    }
}
