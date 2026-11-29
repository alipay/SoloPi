package com.alipay.pi.ui.test.chart

import org.junit.Assert.assertEquals
import org.junit.Test
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.deviceUsedMemoryMb
import com.alipay.pi.data.model.ProcessPerformance
import com.alipay.pi.data.db.PerformanceResponseEventEntity

class PerformanceLineChartTest {
    @Test fun resetAwareHistoryBreaksLinesAndUsesNewBaselines() {
        val samples = (1..4).map { id -> PerformanceSnapshot(timestampMs = id * 1000L, sampleId = id.toLong(),
            batteryCurrentMa = id * 2f, appUidRxBytes = id * 1048576L,
            processes = listOf(ProcessPerformance(pid = 7, name = "fixture", wlanNamespaceRxKb = id * 2f))) }
        fun event(metric: String) = com.alipay.pi.data.db.PerformanceResetEventEntity(id = 1, sessionId = "one", metric = metric, afterSampleId = 2, requestedAtMs = 2500)
        val battery = resetAverageChartPoints(samples, listOf(event("Battery"))) { it.batteryCurrentMa }
        assertEquals(listOf(2f, 3f, null, 6f, 7f), battery.map { it.value })
        val uid = resetUidChartPoints(samples, listOf(event("Network"))) { it.appUidRxBytes }
        assertEquals(listOf(0f, 1f, null, 0f, 1f), uid.map { it.value })
        val wlan = resetWlanChartSeries(samples, listOf(event("Network"))).single().points
        assertEquals(listOf(0f, 2f, null, 0f, 2f), wlan.map { it.rxKb })
        assertEquals(listOf(listOf(0, 1), listOf(3, 4)), contiguousChartIndices(uid.map { it.value }))
    }

    @Test fun resetAwareHistoryRefusesBackwardsTimestamps() {
        val samples = listOf(PerformanceSnapshot(timestampMs = 2, sampleId = 1, batteryCurrentMa = 1f),
            PerformanceSnapshot(timestampMs = 1, sampleId = 2, batteryCurrentMa = 2f))
        val event = com.alipay.pi.data.db.PerformanceResetEventEntity(id = 1, sessionId = "one", metric = "Battery", afterSampleId = 1, requestedAtMs = 2)
        assertEquals(emptyList<SessionChartPoint>(), resetAverageChartPoints(samples, listOf(event)) { it.batteryCurrentMa })
    }
    @Test fun deviceUsedMemoryHistoryKeepsSparseAndInvalidGaps() {
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 1000, metricKey = "Memory", totalMemMb = 1000, availMemMb = 400),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "CPU", totalMemMb = 1000, availMemMb = 100),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "Memory", totalMemMb = 1000, availMemMb = 1001),
            PerformanceSnapshot(timestampMs = 3000, metricKey = "Memory", totalMemMb = 1000, availMemMb = 300))
        val points = sessionChartPoints(samples, "Memory") { it.deviceUsedMemoryMb()?.toFloat() }
        assertEquals(listOf(1000L, 2000L, 3000L), points.map { it.timestampMs })
        assertEquals(listOf(600f, null, 700f), points.map { it.value })
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(points.map { it.value }))
    }
    @Test
    fun reportNetworkRatesPreserveIndependentGaps() {
        val (rx, tx) = networkChartRates(listOf(
            PerformanceSnapshot(timestampMs = 1, rxSpeedKbS = 0f, txSpeedKbS = Float.NaN),
            PerformanceSnapshot(timestampMs = 2, rxSpeedKbS = Float.POSITIVE_INFINITY, txSpeedKbS = 3f),
            PerformanceSnapshot(timestampMs = 3, rxSpeedKbS = 4f)
        ))
        assertEquals(listOf(0f, null, 4f), rx)
        assertEquals(listOf(null, 3f, null), tx)
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(rx))
    }
    @Test
    fun iterationChartsPreserveMissingRunsAndIgnoreInvalidSamples() {
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 1, totalCpuPercent = 2f, rxSpeedKbS = Float.NaN),
            PerformanceSnapshot(timestampMs = 2, totalCpuPercent = Float.POSITIVE_INFINITY, rxSpeedKbS = 4f),
            PerformanceSnapshot(timestampMs = 3, totalCpuPercent = 6f)
        )
        assertEquals(4f, finiteSampleAverage(samples) { it.totalCpuPercent })
        assertEquals(4f, finiteSampleAverage(samples) { it.rxSpeedKbS })
        assertEquals(null, finiteSampleAverage(samples) { it.batteryPowerMw })
        val runs = listOf(IterationPerfPoint(0, meanCpuPercent = 4f, meanRxKbS = 2f),
            IterationPerfPoint(1, meanCpuPercent = Float.NaN, meanTxKbS = 3f),
            IterationPerfPoint(2, meanCpuPercent = 8f, meanRxKbS = 5f))
        val cpu = iterationChartValues(runs) { it.meanCpuPercent }
        assertEquals(listOf(4f, null, 8f), cpu)
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(cpu))
        assertEquals(listOf(2f, null, 5f), iterationChartValues(runs) { it.meanRxKbS })
        assertEquals(listOf(null, 3f, null), iterationChartValues(runs) { it.meanTxKbS })
    }
    @Test
    fun reportChartKeepsMissingAndNonFiniteStepsAsGaps() {
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 1, appPssMb = 99f),
            PerformanceSnapshot(timestampMs = 2, stepId = "a", appPssMb = 1f),
            PerformanceSnapshot(timestampMs = 3, stepId = "b"),
            PerformanceSnapshot(timestampMs = 4, stepId = "c", appPssMb = Float.POSITIVE_INFINITY),
            PerformanceSnapshot(timestampMs = 5, stepId = "d", appPssMb = 4f)
        )
        val (values, labels) = toChartData(samples) { it.appPssMb }
        assertEquals(listOf(1f, null, null, 4f), values)
        assertEquals(listOf("1", "2", "3", "4"), labels)
        assertEquals(listOf(listOf(0), listOf(3)), contiguousChartIndices(values))
        val (missing, _) = toChartData(samples) { it.batteryPowerMw }
        assertEquals(listOf(null, null, null, null), missing)
        assertEquals(listOf(99f), toChartData(samples.take(1)) { it.appPssMb }.first)
    }
    @Test
    fun responseHistoryOrdersByClickTimeAndPreservesZero() {
        val events = listOf(
            PerformanceResponseEventEntity(3, "s", 3000, responseTimeMs = 12, refreshTimeMs = 20, changeEventCount = 1),
            PerformanceResponseEventEntity(2, "s", 1000, responseTimeMs = 5, refreshTimeMs = 8, changeEventCount = 1),
            PerformanceResponseEventEntity(1, "s", 1000, responseTimeMs = 0, refreshTimeMs = 3, changeEventCount = 1)
        )
        val response = responseChartPoints(events, false)
        assertEquals(listOf(1000L, 1000L, 3000L), response.map { it.timestampMs })
        assertEquals(listOf(0f, 5f, 12f), response.map { it.value })
        assertEquals(listOf(3f, 8f, 20f), responseChartPoints(events, true).map { it.value })
        assertEquals(listOf(0f, 0f, 1f), sessionChartPositions(response))
    }
    @Test
    fun batteryAverageUsesChronologicalFiniteSamplesAndRetainsGaps() {
        val current = sessionChartPoints(listOf(
            PerformanceSnapshot(timestampMs = 3000, metricKey = "Battery", batteryCurrentMa = -30f),
            PerformanceSnapshot(timestampMs = 1000, metricKey = "Battery", batteryCurrentMa = -10f),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "Battery", batteryCurrentMa = Float.NaN),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "Temperature", batteryTemperatureC = 22f),
            PerformanceSnapshot(timestampMs = 4000, metricKey = "Battery", batteryCurrentMa = 0f)
        ), "Battery") { it.batteryCurrentMa?.let { value -> -value } }
        assertEquals(listOf(10f, null, 30f, -0f), current.map { it.value })
        val averages = cumulativeChartAverage(current)
        assertEquals(listOf(10f, null, 20f, 40f / 3f), averages.map { it.value })
        assertEquals(listOf(listOf(0), listOf(2, 3)), contiguousChartIndices(averages.map { it.value }))
    }
    @Test
    fun legacyFrameChartUsesFrameTimestampAndPreservesGaps() {
        val points = sessionChartPoints(listOf(
            PerformanceSnapshot(timestampMs = 4000, metricKey = "FPS", frameSampledAtMs = 3000, legacyJankPercent = 10f),
            PerformanceSnapshot(timestampMs = 1000, metricKey = "FPS", frameSampledAtMs = 900, legacyJankPercent = 0f),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "CPU", appCpuPercent = 1f),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "FPS")
        ), "FPS", { it.frameSampledAtMs ?: it.timestampMs }) { it.legacyJankPercent }
        assertEquals(listOf(900L, 2000L, 3000L), points.map { it.timestampMs })
        assertEquals(listOf(0f, null, 10f), points.map { it.value })
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(points.map { it.value }))
    }
    @Test
    fun statusSeriesUsesOnlyStatusSamplesAndDoesNotInventZero() {
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 3, metricKey = "Status", processes = listOf(ProcessPerformance(1, "app", threadCount = 7))),
            PerformanceSnapshot(timestampMs = 1, metricKey = "Status", processes = listOf(ProcessPerformance(1, "app", threadCount = 4))),
            PerformanceSnapshot(timestampMs = 2, metricKey = "CPU", processes = listOf(ProcessPerformance(1, "app", threadCount = 99))),
            PerformanceSnapshot(timestampMs = 4, metricKey = "Status")
        )
        val points = processChartSeries(samples, "Status") { it.threadCount?.toFloat() }.single().points
        assertEquals(listOf(1L, 3L, 4L), points.map { it.timestampMs })
        assertEquals(listOf(4f, 7f, null), points.map { it.value })
    }
    @Test
    fun appCpuHistoryWorksWithoutProcessListAndKeepsGaps() {
        val points = sessionChartPoints(listOf(
            PerformanceSnapshot(timestampMs = 3000, metricKey = "CPU", appCpuPercent = 12f),
            PerformanceSnapshot(timestampMs = 1000, metricKey = "CPU", appCpuPercent = 0f),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "Memory", appPssMb = 4f),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "CPU")
        ), "CPU") { it.appCpuPercent }
        assertEquals(listOf(0f, null, 12f), points.map { it.value })
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(points.map { it.value }))
    }
    @Test
    fun processSeriesPreservesMetricGapsAndSeparatesProcesses() {
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 3000, metricKey = "CPU", processes = listOf(
                ProcessPerformance(1, "app", cpuPercent = 30f), ProcessPerformance(2, "app:worker", cpuPercent = Float.NaN))),
            PerformanceSnapshot(timestampMs = 1000, metricKey = "CPU", processes = listOf(
                ProcessPerformance(1, "app", cpuPercent = 10f), ProcessPerformance(2, "app:worker", cpuPercent = 20f))),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "Memory", processes = listOf(ProcessPerformance(1, "app", pssMb = 5f))),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "CPU", processes = listOf(
                ProcessPerformance(2, "app:worker", cpuPercent = 22f), ProcessPerformance(2, "app:worker", cpuPercent = 24f)))
        )
        val cpu = processChartSeries(samples, "CPU") { it.cpuPercent }
        assertEquals(listOf(1, 2), cpu.map { it.pid })
        assertEquals(listOf(1000L, 2000L, 3000L), cpu[0].points.map { it.timestampMs })
        assertEquals(listOf(10f, null, 30f), cpu[0].points.map { it.value })
        assertEquals(listOf(20f, null, null), cpu[1].points.map { it.value })
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(cpu[0].points.map { it.value }))
        val memory = processChartSeries(samples, "Memory") { it.pssMb }
        assertEquals(listOf(5f), memory.single().points.map { it.value })
        assertEquals(emptyList<ProcessChartSeries>(), processChartSeries(samples, "CPU") { it.cpuDeviceSharePercent })
    }
    @Test fun privateDirtyHistoryKeepsSparseSamplesAndInvalidGaps() {
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 3000, metricKey = "Memory", appPrivateDirtyMb = 8f,
                processes = listOf(ProcessPerformance(1, "app", privateDirtyMb = 7f))),
            PerformanceSnapshot(timestampMs = 1000, metricKey = "Memory", appPrivateDirtyMb = 2f,
                processes = listOf(ProcessPerformance(1, "app", privateDirtyMb = 1f))),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "CPU", appPrivateDirtyMb = 99f),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "Memory", appPrivateDirtyMb = Float.NaN,
                processes = listOf(ProcessPerformance(1, "app", privateDirtyMb = Float.POSITIVE_INFINITY)))
        )
        assertEquals(listOf(2f, null, 8f), sessionChartPoints(samples, "Memory") { it.appPrivateDirtyMb }.map { it.value })
        assertEquals(listOf(1f, null, 7f), processChartSeries(samples, "Memory") { it.privateDirtyMb }.single().points.map { it.value })
    }
    @Test
    fun wlanSeriesUsesProcessSamplingTimeAndPreservesMissingSamples() {
        val series = wlanChartSeries(listOf(
            PerformanceSnapshot(timestampMs = 1000, metricKey = "Network", processes = listOf(
                ProcessPerformance(1, "app", wlanNamespaceRxKb = 2f, wlanNamespaceRxKbS = 1f, wlanNamespaceSampledAtMs = 900),
                ProcessPerformance(2, "app:worker", wlanNamespaceTxKb = 3f))),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "CPU"),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "Network"),
            PerformanceSnapshot(timestampMs = 3000, metricKey = "Network", processes = listOf(
                ProcessPerformance(1, "app", wlanNamespaceRxKb = 5f, wlanNamespaceRxKbS = Float.NaN, wlanNamespaceSampledAtMs = 2900)))
        ))
        assertEquals(listOf(1, 2), series.map { it.pid })
        assertEquals(listOf(900L, 2000L, 2900L), series[0].points.map { it.timestampMs })
        assertEquals(listOf(2f, null, 5f), series[0].points.map { it.rxKb })
        assertEquals(listOf(1f, null, null), series[0].points.map { it.rxKbS })
        assertEquals(listOf(3f, null, null), series[1].points.map { it.txKb })
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(series[0].points.map { it.rxKb }))
    }

    @Test
    fun wlanSeriesDoesNotChooseAmbiguousDuplicateProcess() {
        val process = ProcessPerformance(1, "app", wlanNamespaceRxKb = 2f)
        assertEquals(emptyList<WlanChartSeries>(), wlanChartSeries(listOf(
            PerformanceSnapshot(timestampMs = 1, processes = listOf(process, process))
        )))
    }
    @Test
    fun timelineLabelsAvoidOverlapAtRepeatedAndClusteredTimes() {
        assertEquals(listOf(0, 3), timelineLabelIndices(listOf(0f, 0f, 0.1f, 1f), listOf(30f, 30f, 30f, 30f), 200f))
        assertEquals(listOf(0), timelineLabelIndices(listOf(0f, 0f), listOf(30f, 30f), 200f))
    }
    @Test
    fun sessionTimelineUsesSelectedMetricTimestamp() {
        val points = sessionChartPoints(listOf(
            PerformanceSnapshot(timestampMs = 3000, frameSampledAtMs = 2500, fps = 30),
            PerformanceSnapshot(timestampMs = 4000, frameSampledAtMs = 2000, fps = 40)
        ), "FPS", timestamp = { it.frameSampledAtMs ?: it.timestampMs }) { it.fps?.toFloat() }
        assertEquals(listOf(2000L, 2500L), points.map { it.timestampMs })
        assertEquals(listOf(40f, 30f), points.map { it.value })
    }
    @Test
    fun sessionTimelinePreservesGapsAndUsesActualTime() {
        val points = sessionChartPoints(listOf(
            PerformanceSnapshot(timestampMs = 4000, metricKey = "CPU", totalCpuPercent = 20f),
            PerformanceSnapshot(timestampMs = 1500, metricKey = "Memory", appPssMb = 10f),
            PerformanceSnapshot(timestampMs = 1000, metricKey = "CPU", totalCpuPercent = 0f),
            PerformanceSnapshot(timestampMs = 2000, metricKey = "CPU")
        ), "CPU") { it.totalCpuPercent }
        assertEquals(listOf(1000L, 2000L, 4000L), points.map { it.timestampMs })
        assertEquals(listOf(0f, null, 20f), points.map { it.value })
        val positions = sessionChartPositions(points)
        assertEquals(0f, positions[0], 0f)
        assertEquals(1f / 3f, positions[1], 0.0001f)
        assertEquals(1f, positions[2], 0f)
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(points.map { it.value }))
    }
    @Test
    fun networkSeriesExcludesOtherMetricsButRetainsMissingNetworkSamples() {
        val samples = listOf(
            PerformanceSnapshot(timestampMs = 1, metricKey = "Network", rxSpeedKbS = 1f),
            PerformanceSnapshot(timestampMs = 2, metricKey = "CPU", totalCpuPercent = 20f),
            PerformanceSnapshot(timestampMs = 3, metricKey = "Network"),
            PerformanceSnapshot(timestampMs = 4, metricKey = "Memory", appPssMb = 5f),
            PerformanceSnapshot(timestampMs = 5, metricKey = "Network", rxSpeedKbS = 0f)
        )
        val points = networkChartSnapshots(samples)
        assertEquals(listOf(1L, 3L, 5L), points.map { it.timestampMs })
        assertEquals(listOf(listOf(0), listOf(2)), contiguousChartIndices(points.map { it.rxSpeedKbS }))
        val legacy = PerformanceSnapshot(timestampMs = 6, rxSpeedKbS = 2f)
        assertEquals(listOf(legacy), networkChartSnapshots(listOf(legacy)))
    }
    @Test
    fun missingSamplesBreakLinesWithoutMovingOtherPoints() {
        assertEquals(
            listOf(listOf(1, 2), listOf(4), listOf(6, 7)),
            contiguousChartIndices(listOf(null, 1f, 0f, null, 2f, null, 3f, 4f, null))
        )
    }

    @Test
    fun emptyOrEntirelyMissingSeriesHasNoSegments() {
        assertEquals(emptyList<List<Int>>(), contiguousChartIndices(emptyList()))
        assertEquals(emptyList<List<Int>>(), contiguousChartIndices(listOf(null, null)))
    }
}
