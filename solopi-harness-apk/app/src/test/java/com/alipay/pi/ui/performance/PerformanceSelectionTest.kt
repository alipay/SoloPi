package com.alipay.pi.ui.performance

import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.testing.PerformanceStressLimits
import com.alipay.pi.testing.PerformanceStressState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceSelectionTest {
    @Test fun latestNetworkTotalDoesNotResumeAfterMissingSampleUntilReset() {
        val samples = listOf(PerformanceSnapshot(timestampMs = 1, sampleId = 1, metricKey = "Network", deviceRxBytes = 10),
            PerformanceSnapshot(timestampMs = 2, sampleId = 2, metricKey = "Network"),
            PerformanceSnapshot(timestampMs = 3, sampleId = 3, metricKey = "Network", deviceRxBytes = 20),
            PerformanceSnapshot(timestampMs = 4, sampleId = 4, metricKey = "Network", deviceRxBytes = 30))
        assertNull(latestNetworkTotal(samples, emptyList()) { it.deviceRxBytes })
        val reset = com.alipay.pi.data.db.PerformanceResetEventEntity(id = 1, sessionId = "one", metric = "Network", afterSampleId = 3, requestedAtMs = 4)
        assertNull(latestNetworkTotal(samples.take(3), listOf(reset)) { it.deviceRxBytes })
        assertEquals(0.0, requireNotNull(latestNetworkTotal(samples, listOf(reset)) { it.deviceRxBytes }), 0.0)
        assertEquals(0.0, requireNotNull(latestNetworkTotal(samples.take(1), emptyList()) { it.deviceRxBytes }), 0.0)
    }

    @Test
    fun fpsHintUsesItsOwnSampleAndOnlyAppearsWhenLocalAdbIsAbsent() {
        val session = PerformanceSessionEntity(id = "run", name = "Run", targetPackage = "own.app", selectedItems = "CPU,FPS", sampleIntervalMs = 1000)
        val fps = PerformanceSnapshot(timestampMs = 1, metricKey = "FPS", collectionMethod = "android_api")
        val cpu = PerformanceSnapshot(timestampMs = 2, metricKey = "CPU", collectionMethod = "android_api")
        assertTrue(showFpsAdbHint(session, listOf(fps, cpu)))
        assertFalse(showFpsAdbHint(session, listOf(fps, cpu.copy(collectionMethod = "adb"))))
        assertFalse(showFpsAdbHint(session, listOf(cpu)))
        assertFalse(showFpsAdbHint(session, listOf(fps.copy(fps = 60))))
        assertFalse(showFpsAdbHint(session, listOf(fps.copy(collectionMethod = "adb"))))
        assertTrue(showFpsForegroundHint(session, listOf(fps.copy(collectionMethod = "adb"))))
        assertFalse(showFpsForegroundHint(session, listOf(fps)))
        assertFalse(showFpsForegroundHint(session, listOf(fps.copy(collectionMethod = "adb", fps = 60))))
        assertFalse(showFpsForegroundHint(session.copy(status = PerformanceSessionStatus.COMPLETED), listOf(fps.copy(collectionMethod = "adb"))))
        assertFalse(showFpsAdbHint(session.copy(selectedItems = "CPU"), listOf(fps)))
        assertFalse(showFpsAdbHint(session.copy(status = PerformanceSessionStatus.COMPLETED), listOf(fps)))
        assertTrue(showFpsAdbHint(session, listOf(fps.copy(metricKey = null))))
    }

    @Test
    fun otherAppHintRequiresSelectedMissingMetricAndAndroidApiSample() {
        val session = PerformanceSessionEntity(id = "run", name = "Run", targetPackage = "other.app", selectedItems = "CPU,Memory", sampleIntervalMs = 1000)
        val missing = PerformanceSnapshot(timestampMs = 1, collectionMethod = "android_api")
        assertTrue(showLocalAdbHint(session, listOf(missing), "own.app"))
        assertFalse(showLocalAdbHint(session, emptyList(), "own.app"))
        assertFalse(showLocalAdbHint(session, listOf(missing), "other.app"))
        assertFalse(showLocalAdbHint(session.copy(selectedItems = "FPS"), listOf(missing), "own.app"))
        assertFalse(showLocalAdbHint(session, listOf(missing.copy(collectionMethod = "adb")), "own.app"))
        assertFalse(showLocalAdbHint(session, listOf(missing.copy(appCpuPercent = 0f, appPssMb = 0f)), "own.app"))
        assertFalse(showLocalAdbHint(session.copy(status = PerformanceSessionStatus.COMPLETED), listOf(missing), "own.app"))
        assertFalse(showLocalAdbHint(session.copy(selectedItems = "Memory"), listOf(missing.copy(metricKey = "CPU")), "own.app"))
    }

    @Test
    fun historySelectionSurvivesRunningSessionUpdatesAndRecoversWhenDeleted() {
        val history = PerformanceSessionEntity(id = "history", name = "History", targetPackage = "example.app",
            status = PerformanceSessionStatus.COMPLETED, sampleIntervalMs = 1000)
        val running = PerformanceSessionEntity(id = "running", name = "Running", targetPackage = "example.app", sampleIntervalMs = 1000)
        val empty = PerformanceViewModel.State(stress = PerformanceStressState(limits = PerformanceStressLimits(1, 8)))
        val started = empty.withSessions(listOf(history)).withSessions(listOf(running, history))
        assertEquals("running", started.selectedSessionId)
        val selected = started.withSelection("history").withSessions(listOf(running.copy(sampleCount = 2), history))
        assertEquals("history", selected.selectedSessionId)
        assertEquals("running", selected.runningSession?.id)
        assertEquals("running", selected.withSessions(listOf(running)).selectedSessionId)
        val next = running.copy(id = "next")
        assertEquals("next", selected.withSessions(listOf(next, history)).selectedSessionId)
    }

    @Test
    fun switchingSessionClearsSamplesAndResponseSummaryUntilNewDataArrives() {
        val sample = PerformanceSnapshot(timestampMs = 1, legacyFpsEstimate = 47)
        val response = PerformanceResponseEventEntity(sessionId = "old", clickedAtMs = 1,
            responseTimeMs = 2, refreshTimeMs = 3, changeEventCount = 1)
        val reset = com.alipay.pi.data.db.PerformanceResetEventEntity(sessionId = "old", metric = "Battery", afterSampleId = 1, requestedAtMs = 2)
        val initial = PerformanceViewModel.State(
            selectedSessionId = "old", snapshots = listOf(sample), responseEvents = listOf(response),
            resetEvents = listOf(reset),
            stress = PerformanceStressState(limits = PerformanceStressLimits(1, 8))
        )

        assertEquals(sample, initial.withSelection("old").latestSnapshot)
        val switched = initial.withSelection("new")
        assertEquals("new", switched.selectedSessionId)
        assertNull(switched.latestSnapshot)
        assertEquals(emptyList<PerformanceResponseEventEntity>(), switched.responseEvents)
        assertEquals(emptyList<com.alipay.pi.data.db.PerformanceResetEventEntity>(), switched.resetEvents)
        assertNull(initial.withSelection(null).latestSnapshot)
    }
}
