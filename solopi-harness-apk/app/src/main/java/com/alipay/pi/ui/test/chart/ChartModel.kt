package com.alipay.pi.ui.test.chart

import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.ProcessPerformance
import com.alipay.pi.data.repository.TestRepository

/** Chart display mode. */
enum class ChartMode {
    /** Single report: x-axis = step index. */
    SINGLE_REPORT,
    /** Run aggregate: x-axis = iteration index. */
    RUN_AGGREGATE
}

/** A single iteration's mean performance for run-aggregate charts. */
data class IterationPerfPoint(
    val iterationIndex: Int,
    val meanPssMb: Float? = null,
    val meanCpuPercent: Float? = null,
    val meanFps: Float? = null,
    val meanRxKbS: Float? = null,
    val meanTxKbS: Float? = null,
    val meanPowerMw: Float? = null,
    val meanBatteryTempC: Float? = null
)

internal fun iterationChartValues(points: List<IterationPerfPoint>, value: (IterationPerfPoint) -> Float?): List<Float?> =
    points.map { value(it)?.takeIf(Float::isFinite) }

internal fun finiteSampleAverage(samples: List<PerformanceSnapshot>, value: (PerformanceSnapshot) -> Float?): Float? =
    samples.mapNotNull { value(it)?.takeIf(Float::isFinite) }.average().toFloat().takeIf(Float::isFinite)

internal fun networkChartSnapshots(snapshots: List<PerformanceSnapshot>): List<PerformanceSnapshot> {
    val stepped = snapshots.filter { it.stepId != null }
    return (if (stepped.isNotEmpty()) stepped else snapshots)
        .filter { it.metricKey == null || it.metricKey == "Network" }
}

internal fun networkChartRates(snapshots: List<PerformanceSnapshot>): Pair<List<Float?>, List<Float?>> =
    snapshots.map { it.rxSpeedKbS?.takeIf(Float::isFinite) } to
        snapshots.map { it.txSpeedKbS?.takeIf(Float::isFinite) }

internal data class SessionChartPoint(val timestampMs: Long, val value: Float?)

internal fun resetAverageChartPoints(
    snapshots: List<PerformanceSnapshot>, events: List<com.alipay.pi.data.db.PerformanceResetEventEntity>,
    value: (PerformanceSnapshot) -> Float?
): List<SessionChartPoint> {
    val points = com.alipay.pi.testing.PerformanceResetSegments.split(snapshots, events, "Battery") ?: return emptyList()
    val values = com.alipay.pi.testing.PerformanceResetSegments.averages(points, value)
    return resetChartPoints(values) { it.timestampMs }
}

internal fun resetUidChartPoints(
    snapshots: List<PerformanceSnapshot>, events: List<com.alipay.pi.data.db.PerformanceResetEventEntity>,
    value: (PerformanceSnapshot) -> Long?
): List<SessionChartPoint> = cumulativeNetworkChartPoints(snapshots, events,
    { it.appUidTrafficSampledAtMs ?: it.timestampMs }, value)

internal fun cumulativeNetworkChartPoints(
    snapshots: List<PerformanceSnapshot>, events: List<com.alipay.pi.data.db.PerformanceResetEventEntity>,
    timestamp: (PerformanceSnapshot) -> Long,
    value: (PerformanceSnapshot) -> Long?
): List<SessionChartPoint> {
    val points = com.alipay.pi.testing.PerformanceResetSegments.split(snapshots, events, "Network") ?: return emptyList()
    val values = com.alipay.pi.testing.PerformanceResetSegments.cumulativeBytes(points, value)
        .map { it.copy(value = it.value?.div(1048576.0)) }
    return resetChartPoints(values, timestamp)
}

private fun resetChartPoints(
    values: List<com.alipay.pi.testing.PerformanceResetSegments.Value>, timestamp: (PerformanceSnapshot) -> Long
): List<SessionChartPoint> {
    val times = values.map { timestamp(it.point.sample) }
    if (times.zipWithNext().any { (a, b) -> a > b }) return emptyList()
    return values.flatMap { result ->
        val time = timestamp(result.point.sample)
        val point = SessionChartPoint(time, result.value?.toFloat()?.takeIf(Float::isFinite))
        if (result.point.beginsEpoch) listOf(SessionChartPoint(time, null), point) else listOf(point)
    }
}

internal fun responseChartPoints(events: List<PerformanceResponseEventEntity>, refresh: Boolean): List<SessionChartPoint> =
    events.sortedWith(compareBy<PerformanceResponseEventEntity> { it.clickedAtMs }.thenBy { it.id })
        .map { SessionChartPoint(it.clickedAtMs, (if (refresh) it.refreshTimeMs else it.responseTimeMs).toFloat()) }

internal fun cumulativeChartAverage(points: List<SessionChartPoint>): List<SessionChartPoint> {
    var count = 0L
    var mean = 0.0
    return points.map { point ->
        val value = point.value?.takeIf(Float::isFinite)
        if (value == null) point.copy(value = null) else {
            count++
            mean += (value.toDouble() - mean) / count
            point.copy(value = mean.toFloat().takeIf(Float::isFinite))
        }
    }
}

internal data class ProcessChartSeries(val pid: Int, val name: String, val points: List<SessionChartPoint>)

internal fun processChartSeries(
    snapshots: List<PerformanceSnapshot>, metric: String, value: (ProcessPerformance) -> Float?
): List<ProcessChartSeries> {
    val samples = snapshots.filter { it.metricKey == null || it.metricKey == metric }.sortedBy { it.timestampMs }
    val keys = samples.flatMap { it.processes.orEmpty() }.map { it.pid to it.name }.distinct()
    return keys.mapNotNull { (pid, name) ->
        val points = samples.map { sample ->
            val process = sample.processes.orEmpty().filter { it.pid == pid && it.name == name }.singleOrNull()
            SessionChartPoint(sample.timestampMs, process?.let(value)?.takeIf(Float::isFinite))
        }
        if (points.none { it.value != null }) null else ProcessChartSeries(pid, name, points)
    }
}

internal data class WlanChartPoint(
    val timestampMs: Long,
    val rxKb: Float?, val txKb: Float?, val rxKbS: Float?, val txKbS: Float?
)

internal data class WlanChartSeries(val pid: Int, val name: String, val points: List<WlanChartPoint>)

internal fun wlanChartSeries(snapshots: List<PerformanceSnapshot>): List<WlanChartSeries> {
    val network = snapshots.filter { it.metricKey == null || it.metricKey == "Network" }
    val keys = network.flatMap { it.processes.orEmpty() }.map { it.pid to it.name }.distinct()
    return keys.mapNotNull { (pid, name) ->
        val points = network.map { snapshot ->
            val p = snapshot.processes.orEmpty().filter { it.pid == pid && it.name == name }.singleOrNull()
            WlanChartPoint(p?.wlanNamespaceSampledAtMs ?: snapshot.timestampMs,
                p?.wlanNamespaceRxKb?.takeIf(Float::isFinite), p?.wlanNamespaceTxKb?.takeIf(Float::isFinite),
                p?.wlanNamespaceRxKbS?.takeIf(Float::isFinite), p?.wlanNamespaceTxKbS?.takeIf(Float::isFinite))
        }.sortedBy { it.timestampMs }
        if (points.none { it.rxKb != null || it.txKb != null || it.rxKbS != null || it.txKbS != null }) null
        else WlanChartSeries(pid, name, points)
    }
}

internal fun resetWlanChartSeries(
    snapshots: List<PerformanceSnapshot>, events: List<com.alipay.pi.data.db.PerformanceResetEventEntity>
): List<WlanChartSeries> {
    val points = com.alipay.pi.testing.PerformanceResetSegments.split(snapshots, events, "Network") ?: return emptyList()
    val identities = points.flatMap { it.sample.processes.orEmpty() }.map { it.pid to it.name }.distinct()
    return identities.mapNotNull { (pid, name) ->
        fun process(sample: PerformanceSnapshot) = sample.processes.orEmpty().singleOrNull { it.pid == pid && it.name == name }
        val rx = com.alipay.pi.testing.PerformanceResetSegments.cumulativeFloats(points) { process(it)?.wlanNamespaceRxKb }
        val tx = com.alipay.pi.testing.PerformanceResetSegments.cumulativeFloats(points) { process(it)?.wlanNamespaceTxKb }
        val times = points.map { process(it.sample)?.wlanNamespaceSampledAtMs ?: it.sample.timestampMs }
        if (times.zipWithNext().any { (a, b) -> a > b }) return@mapNotNull null
        val result = points.indices.flatMap { index ->
            val point = points[index]
            val time = times[index]
            val process = process(point.sample)
            val item = WlanChartPoint(time, rx[index].value?.toFloat()?.takeIf(Float::isFinite),
                tx[index].value?.toFloat()?.takeIf(Float::isFinite), process?.wlanNamespaceRxKbS?.takeIf(Float::isFinite),
                process?.wlanNamespaceTxKbS?.takeIf(Float::isFinite))
            if (point.beginsEpoch) listOf(WlanChartPoint(time, null, null, null, null), item) else listOf(item)
        }
        if (result.none { it.rxKb != null || it.txKb != null || it.rxKbS != null || it.txKbS != null }) null
        else WlanChartSeries(pid, name, result)
    }
}

internal fun sessionChartPoints(
    snapshots: List<PerformanceSnapshot>,
    metric: String,
    timestamp: (PerformanceSnapshot) -> Long = { it.timestampMs },
    value: (PerformanceSnapshot) -> Float?
): List<SessionChartPoint> = snapshots.asSequence()
    .filter { it.metricKey == null || it.metricKey == metric }
    .map { SessionChartPoint(timestamp(it), value(it)?.takeIf(Float::isFinite)) }
    .sortedBy { it.timestampMs }
    .toList()

internal fun sessionChartPositions(points: List<SessionChartPoint>): List<Float> {
    if (points.isEmpty()) return emptyList()
    val first = points.first().timestampMs.toDouble()
    val span = points.last().timestampMs.toDouble() - first
    if (span <= 0.0) return List(points.size) { 0f }
    return points.map { ((it.timestampMs.toDouble() - first) / span).toFloat().coerceIn(0f, 1f) }
}

/**
 * Extract chart-ready data from a list of [PerformanceSnapshot] for a single report.
 * Returns a list of y-values and x-labels for a given metric extractor.
 */
fun toChartData(
    snapshots: List<PerformanceSnapshot>,
    metricExtractor: (PerformanceSnapshot) -> Float?
): Pair<List<Float?>, List<String>> {
    // Prefer snapshots with stepId (after-step measurements), but fall back to all
    // snapshots if none have a stepId (e.g. very fast execution only got baseline)
    val stepped = snapshots.filter { it.stepId != null }
    val useSnapshots = if (stepped.isNotEmpty()) stepped else snapshots
    return useSnapshots.map { metricExtractor(it)?.takeIf(Float::isFinite) } to
        useSnapshots.indices.map { (it + 1).toString() }
}

/**
 * Compute per-iteration mean performance from run-level reports.
 * Each report in the run represents one iteration.
 */
suspend fun computeIterationPerf(
    reports: List<TestReportEntity>,
    testRepository: TestRepository
): List<IterationPerfPoint> {
    return reports.mapIndexed { idx, report ->
        val snaps = testRepository.decodePerformance(report.performanceJson)
        if (snaps.isEmpty()) {
            IterationPerfPoint(iterationIndex = idx)
        } else {
            IterationPerfPoint(
                iterationIndex = idx,
                meanPssMb = finiteSampleAverage(snaps) { it.appPssMb },
                meanCpuPercent = finiteSampleAverage(snaps) { it.totalCpuPercent },
                meanFps = finiteSampleAverage(snaps) { it.fps?.toFloat() },
                meanRxKbS = finiteSampleAverage(snaps) { it.rxSpeedKbS },
                meanTxKbS = finiteSampleAverage(snaps) { it.txSpeedKbS },
                meanPowerMw = finiteSampleAverage(snaps) { it.batteryPowerMw },
                meanBatteryTempC = finiteSampleAverage(snaps) { it.batteryTemperatureC }
            )
        }
    }
}
