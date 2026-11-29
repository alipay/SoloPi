package com.alipay.pi.ui.test.chart

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alipay.pi.R
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.deviceUsedMemoryMb
import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.testing.summarizePerformanceSeries

@Composable
fun ResponseHistoryCharts(events: List<PerformanceResponseEventEntity>, modifier: Modifier = Modifier) {
    if (events.isEmpty()) return
    val response = responseChartPoints(events, false)
    val refresh = responseChartPoints(events, true)
    Card(modifier = modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(stringResource(R.string.perf_response_history), style = MaterialTheme.typography.titleMedium)
            SessionLineChart(response, stringResource(R.string.perf_response_history_response), "ms")
            SessionLineChart(refresh, stringResource(R.string.perf_response_history_refresh), "ms")
        }
    }
}

@Composable
private fun SessionLineChart(points: List<SessionChartPoint>, title: String, unit: String) {
    PerformanceLineChart(points.map { it.value }, sessionLabels(points), title, unit, xPositions = sessionChartPositions(points))
    SessionStatistics(points, unit)
}

@Composable
private fun SessionNetworkChart(rx: List<SessionChartPoint>, tx: List<SessionChartPoint>, title: String, unit: String) {
    val download = stringResource(R.string.test_chart_download)
    val upload = stringResource(R.string.test_chart_upload)
    DualLineChart(rx.map { it.value }, tx.map { it.value }, sessionLabels(rx), title, unit,
        download, upload, xPositions = sessionChartPositions(rx))
    SessionStatistics(rx, unit, download)
    SessionStatistics(tx, unit, upload)
}

private fun sessionLabels(points: List<SessionChartPoint>): List<String> {
    val start = points.firstOrNull()?.timestampMs ?: return emptyList()
    return points.map { "%.1fs".format((it.timestampMs - start) / 1_000.0) }
}

@Composable
private fun SessionStatistics(points: List<SessionChartPoint>, unit: String, label: String? = null) {
    val summary = remember(points) {
        summarizePerformanceSeries(points, SessionChartPoint::timestampMs, SessionChartPoint::value)
    } ?: return
    val text = stringResource(R.string.perf_chart_statistics,
        "%.2f %s".format(summary.average, unit), "%.2f %s".format(summary.min, unit),
        "%.2f %s".format(summary.max, unit), summary.integral?.let { "%.2f %s·s".format(it, unit) } ?: "—")
    Text(if (label == null) text else "$label · $text", style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.padding(bottom = 6.dp))
}

/**
 * A card containing tabbed performance line charts.
 * Supports both single-report mode (step-indexed) and run-aggregate mode (iteration-indexed).
 */
@Composable
fun PerformanceChartsCard(
    mode: ChartMode,
    snapshots: List<PerformanceSnapshot> = emptyList(),
    iterationPerfPoints: List<IterationPerfPoint> = emptyList(),
    modifier: Modifier = Modifier,
    sessionTimeline: Boolean = false,
    resetEvents: List<com.alipay.pi.data.db.PerformanceResetEventEntity> = emptyList()
) {
    val (selectedTab, setSelectedTab) = remember(sessionTimeline) { mutableIntStateOf(0) }
    val chartTabs = listOf(
        stringResource(R.string.test_chart_memory),
        stringResource(R.string.test_chart_cpu),
        stringResource(R.string.test_chart_fps),
        stringResource(R.string.test_chart_network),
        stringResource(R.string.test_chart_battery)
    ) + if (sessionTimeline) listOf(stringResource(R.string.perf_chart_status)) else emptyList()

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = stringResource(R.string.test_chart_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            ScrollableTabRow(selectedTabIndex = selectedTab, edgePadding = 0.dp) {
                chartTabs.forEachIndexed { idx, label ->
                    Tab(
                        selected = idx == selectedTab,
                        onClick = { setSelectedTab(idx) },
                        text = { Text(label, maxLines = 1) }
                    )
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            if (sessionTimeline) {
                SessionTimelineChart(selectedTab, snapshots, resetEvents)
            } else when (selectedTab) {
                0 -> MemoryChart(mode, snapshots, iterationPerfPoints)
                1 -> CpuChart(mode, snapshots, iterationPerfPoints)
                2 -> FpsChart(mode, snapshots, iterationPerfPoints)
                3 -> NetworkChart(mode, snapshots, iterationPerfPoints)
                4 -> BatteryChart(mode, snapshots, iterationPerfPoints)
            }
        }
    }
}

@Composable
private fun SessionTimelineChart(tab: Int, snapshots: List<PerformanceSnapshot>, resetEvents: List<com.alipay.pi.data.db.PerformanceResetEventEntity>) {
    if (tab == 5) {
        val hasStatus = processChartSeries(snapshots, "Status") { it.vmSizeMb }.isNotEmpty() ||
            processChartSeries(snapshots, "Status") { it.vmRssMb }.isNotEmpty() ||
            processChartSeries(snapshots, "Status") { it.threadCount?.toFloat() }.isNotEmpty()
        if (!hasStatus) {
            Text(stringResource(R.string.test_chart_no_data), style = MaterialTheme.typography.bodySmall)
        } else {
            ProcessMetricCharts(snapshots, "Status", "VmSize", "MB") { it.vmSizeMb }
            ProcessMetricCharts(snapshots, "Status", "VmRSS", "MB") { it.vmRssMb }
            ProcessMetricCharts(snapshots, "Status", stringResource(R.string.perf_threads), stringResource(R.string.perf_chart_threads_unit)) { it.threadCount?.toFloat() }
        }
        return
    }
    val metric = listOf("Memory", "CPU", "FPS", "Network", "Battery")[tab]
    val memoryFallback = tab == 0 && snapshots.none { it.appPssMb != null }
    val fpsFallback = tab == 2 && snapshots.none { it.fps != null }
    val batteryFallback = tab == 4 && snapshots.none { it.batteryPowerMw != null }
    val extractor: (PerformanceSnapshot) -> Float? = when (tab) {
        0 -> { s -> if (memoryFallback) s.availMemMb?.toFloat() else s.appPssMb }
        1 -> { s -> s.totalCpuPercent }
        2 -> { s -> if (fpsFallback) s.jankyFrames?.toFloat() else s.fps?.toFloat() }
        3 -> { s -> s.rxSpeedKbS }
        else -> { s -> if (batteryFallback) s.batteryTemperatureC else s.batteryPowerMw }
    }
    val points = sessionChartPoints(snapshots, if (batteryFallback) "Temperature" else metric,
        timestamp = { if (tab == 2 && !fpsFallback) it.frameSampledAtMs ?: it.timestampMs else it.timestampMs }, value = extractor)
    if (tab == 3) {
        val tx = sessionChartPoints(snapshots, metric) { it.txSpeedKbS }
        SessionNetworkChart(points, tx, stringResource(R.string.perf_device_network_speed), "KB/s")
        val deviceRx = cumulativeNetworkChartPoints(snapshots, resetEvents, PerformanceSnapshot::timestampMs) { it.deviceRxBytes }
        val deviceTx = cumulativeNetworkChartPoints(snapshots, resetEvents, PerformanceSnapshot::timestampMs) { it.deviceTxBytes }
        if (deviceRx.any { it.value != null } || deviceTx.any { it.value != null }) {
            SessionNetworkChart(deviceRx, deviceTx, stringResource(R.string.perf_reset_device_total), "MB")
        }
        val uidTime: (PerformanceSnapshot) -> Long = { it.appUidTrafficSampledAtMs ?: it.timestampMs }
        val hasNetworkReset = resetEvents.any { it.metric == "Network" }
        val rxBytes = resetUidChartPoints(snapshots, resetEvents) { it.appUidRxBytes }
        val txBytes = resetUidChartPoints(snapshots, resetEvents) { it.appUidTxBytes }
        if (rxBytes.any { it.value != null } || txBytes.any { it.value != null }) {
            SessionNetworkChart(rxBytes, txBytes,
                stringResource(if (hasNetworkReset) R.string.perf_reset_uid_history else R.string.perf_reset_app_total), "MB")
        }
        val rxRate = sessionChartPoints(snapshots, metric, uidTime) { it.appUidRxSpeedKbS }
        val txRate = sessionChartPoints(snapshots, metric, uidTime) { it.appUidTxSpeedKbS }
        if (rxRate.any { it.value != null } || txRate.any { it.value != null }) {
            SessionNetworkChart(rxRate, txRate, stringResource(R.string.perf_app_traffic_speed), "KB/s")
        }
        WlanNetworkCharts(snapshots, resetEvents)
    } else {
        val title = when (tab) {
            0 -> stringResource(if (memoryFallback) R.string.test_chart_available_memory else R.string.test_chart_memory_pss)
            1 -> stringResource(R.string.test_chart_system_cpu)
            2 -> stringResource(if (fpsFallback) R.string.test_chart_janky_frames else R.string.test_chart_frame_rate)
            else -> stringResource(if (batteryFallback) R.string.test_chart_battery_temperature else R.string.perf_battery_power_system)
        }
        val unit = when { tab == 2 && fpsFallback -> stringResource(R.string.test_chart_frame_unit); batteryFallback -> "°C"; else -> listOf("MB", "%", "fps", "KB/s", "mW")[tab] }
        SessionLineChart(points, title, unit)
        if (tab == 0) {
            val used = sessionChartPoints(snapshots, "Memory") { it.deviceUsedMemoryMb()?.toFloat() }
            if (used.any { it.value != null }) {
                SessionLineChart(used, stringResource(R.string.perf_device_used_memory), "MB")
            }
            val dirty = sessionChartPoints(snapshots, "Memory") { it.appPrivateDirtyMb }
            if (dirty.any { it.value != null }) {
                SessionLineChart(dirty, stringResource(R.string.perf_memory_private_dirty), "MB")
            }
            ProcessMetricCharts(snapshots, "Memory", stringResource(R.string.perf_memory_pss), "MB") { it.pssMb }
            ProcessMetricCharts(snapshots, "Memory", stringResource(R.string.perf_memory_private_dirty), "MB") { it.privateDirtyMb }
        }
        if (tab == 2) {
            val frameTime: (PerformanceSnapshot) -> Long = { it.frameSampledAtMs ?: it.timestampMs }
            val estimates = listOf(
                Triple(stringResource(R.string.perf_legacy_chart_fps), "fps", sessionChartPoints(snapshots, "FPS", frameTime) { it.legacyFpsEstimate?.toFloat() }),
                Triple(stringResource(R.string.perf_legacy_chart_jank), stringResource(R.string.test_chart_frame_unit), sessionChartPoints(snapshots, "FPS", frameTime) { it.legacyJankyFrames?.toFloat() }),
                Triple(stringResource(R.string.perf_legacy_chart_max), "ms", sessionChartPoints(snapshots, "FPS", frameTime) { it.legacyMaxFrameMs?.toFloat() }),
                Triple(stringResource(R.string.perf_legacy_chart_percent), "%", sessionChartPoints(snapshots, "FPS", frameTime) { it.legacyJankPercent })
            )
            if (estimates.any { (_, _, series) -> series.any { it.value != null } }) {
                Text(stringResource(R.string.perf_legacy_chart_scope), style = MaterialTheme.typography.bodySmall)
                estimates.forEach { (name, unit, series) ->
                    if (series.any { it.value != null }) {
                        SessionLineChart(series, name, unit)
                    }
                }
            }
        }
        if (tab == 4) BatterySessionCharts(snapshots, batteryFallback, resetEvents)
        if (tab == 1) {
            val appCpu = sessionChartPoints(snapshots, "CPU") { it.appCpuPercent }
            if (appCpu.any { it.value != null }) {
                SessionLineChart(appCpu, stringResource(R.string.perf_app_cpu_history), "%")
            }
            ProcessMetricCharts(snapshots, "CPU", stringResource(R.string.perf_cpu_per_core), "%") { it.cpuPercent }
            ProcessMetricCharts(snapshots, "CPU", stringResource(R.string.perf_cpu_device_share), "%") { it.cpuDeviceSharePercent }
            ProcessMetricCharts(snapshots, "CPU", stringResource(R.string.perf_cpu_with_children), "%") { it.cpuDeviceShareWithChildrenPercent }
            val temperature = sessionChartPoints(snapshots, "Temperature") { it.cpuTemperatureC }
            if (temperature.any { it.value != null }) {
                SessionLineChart(temperature, stringResource(R.string.perf_metric_cpu_temperature), "°C")
            }
        }
    }
}

@Composable
private fun BatterySessionCharts(snapshots: List<PerformanceSnapshot>, temperatureAlreadyShown: Boolean, resetEvents: List<com.alipay.pi.data.db.PerformanceResetEventEntity>) {
    val current = sessionChartPoints(snapshots, "Battery") { it.batteryCurrentMa?.let { value -> -value } }
    val power = sessionChartPoints(snapshots, "Battery") { it.batteryPowerMw?.let { value -> -value } }
    val voltage = sessionChartPoints(snapshots, "Battery") { it.batteryVoltageMv?.toFloat() }
    val temperature = sessionChartPoints(snapshots, "Temperature") { it.batteryTemperatureC }
    val series = listOf(
        Triple(stringResource(R.string.perf_battery_discharge_current), "mA", current),
        Triple(stringResource(if (resetEvents.any { it.metric == "Battery" }) R.string.perf_reset_current_history else R.string.perf_battery_average_current), "mA", if (resetEvents.any { it.metric == "Battery" }) resetAverageChartPoints(snapshots, resetEvents) { it.batteryCurrentMa?.let { value -> -value } } else cumulativeChartAverage(current)),
        Triple(stringResource(R.string.perf_battery_discharge_power), "mW", power),
        Triple(stringResource(if (resetEvents.any { it.metric == "Battery" }) R.string.perf_reset_power_history else R.string.perf_battery_average_power), "mW", if (resetEvents.any { it.metric == "Battery" }) resetAverageChartPoints(snapshots, resetEvents) { it.batteryPowerMw?.let { value -> -value } } else cumulativeChartAverage(power)),
        Triple(stringResource(R.string.perf_battery_voltage_history), "mV", voltage)
    ) + if (temperatureAlreadyShown) emptyList() else listOf(Triple(stringResource(R.string.test_chart_battery_temperature), "°C", temperature))
    series.forEach { (title, unit, points) ->
        if (points.any { it.value != null }) {
            SessionLineChart(points, title, unit)
        }
    }
}

@Composable
private fun ProcessMetricCharts(
    snapshots: List<PerformanceSnapshot>, metric: String, title: String, unit: String,
    value: (com.alipay.pi.data.model.ProcessPerformance) -> Float?
) {
    processChartSeries(snapshots, metric, value).forEach { series ->
        val points = series.points
        SessionLineChart(points, "${series.name} (PID ${series.pid}) · $title", unit)
    }
}

@Composable
private fun WlanNetworkCharts(snapshots: List<PerformanceSnapshot>, resetEvents: List<com.alipay.pi.data.db.PerformanceResetEventEntity>) {
    val seriesList = if (resetEvents.any { it.metric == "Network" }) resetWlanChartSeries(snapshots, resetEvents) else wlanChartSeries(snapshots)
    seriesList.forEach { series ->
        val points = series.points
        Text("${series.name} (PID ${series.pid})", style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.perf_wlan_namespace_scope), style = MaterialTheme.typography.labelSmall)
        if (points.any { it.rxKb != null || it.txKb != null }) {
            SessionNetworkChart(points.map { SessionChartPoint(it.timestampMs, it.rxKb) },
                points.map { SessionChartPoint(it.timestampMs, it.txKb) },
                stringResource(if (resetEvents.any { it.metric == "Network" }) R.string.perf_reset_wlan_history else R.string.perf_wlan_history_total), "KB")
        }
        if (points.any { it.rxKbS != null || it.txKbS != null }) {
            SessionNetworkChart(points.map { SessionChartPoint(it.timestampMs, it.rxKbS) },
                points.map { SessionChartPoint(it.timestampMs, it.txKbS) },
                stringResource(R.string.perf_wlan_history_speed), "KB/s")
        }
    }
}

@Composable
private fun MemoryChart(
    mode: ChartMode,
    snapshots: List<PerformanceSnapshot>,
    iterationPerfs: List<IterationPerfPoint>
) {
    when (mode) {
        ChartMode.SINGLE_REPORT -> {
            // Prefer PSS; fall back to availMemMb if PSS is all-null
            val (pssData, pssLabels) = toChartData(snapshots) { it.appPssMb }
            if (pssData.any { it != null }) {
                PerformanceLineChart(pssData, pssLabels, stringResource(R.string.test_chart_memory_pss), "MB")
            } else {
                val (availData, availLabels) = toChartData(snapshots) { it.availMemMb?.toFloat() }
                PerformanceLineChart(availData, availLabels, stringResource(R.string.test_chart_available_memory), "MB")
            }
        }
        ChartMode.RUN_AGGREGATE -> {
            val pssPoints = iterationChartValues(iterationPerfs) { it.meanPssMb }
            if (pssPoints.any { it != null }) {
                PerformanceLineChart(
                    pssPoints,
                    iterationPerfs.map { stringResource(R.string.test_chart_iteration, it.iterationIndex + 1) },
                    stringResource(R.string.test_chart_average_memory), "MB"
                )
            } else {
                // Show a simple placeholder since availMem isn't tracked per-iteration
                PerformanceLineChart(emptyList(), emptyList(), stringResource(R.string.test_chart_average_memory), "MB")
            }
        }
    }
}

@Composable
private fun CpuChart(
    mode: ChartMode,
    snapshots: List<PerformanceSnapshot>,
    iterationPerfs: List<IterationPerfPoint>
) {
    when (mode) {
        ChartMode.SINGLE_REPORT -> {
            val (data, labels) = toChartData(snapshots) { it.totalCpuPercent }
            if (data.isNotEmpty()) {
                PerformanceLineChart(data, labels, stringResource(R.string.test_chart_system_cpu), "%")
            } else {
                PerformanceLineChart(data, labels, stringResource(R.string.test_chart_system_cpu), "%")
            }
            val (cpuTemp, cpuTempLabels) = toChartData(snapshots) { it.cpuTemperatureC }
            if (cpuTemp.any { it != null }) PerformanceLineChart(cpuTemp, cpuTempLabels, stringResource(R.string.perf_metric_cpu_temperature), "°C")
        }
        ChartMode.RUN_AGGREGATE -> {
            val points = iterationChartValues(iterationPerfs) { it.meanCpuPercent }
            if (points.none { it != null }) {
                PerformanceLineChart(emptyList(), emptyList(), stringResource(R.string.test_chart_system_cpu), "%")
            } else {
                PerformanceLineChart(
                    points,
                    iterationPerfs.map { stringResource(R.string.test_chart_iteration, it.iterationIndex + 1) },
                    stringResource(R.string.test_chart_average_cpu), "%"
                )
            }
        }
    }
}

@Composable
private fun FpsChart(
    mode: ChartMode,
    snapshots: List<PerformanceSnapshot>,
    iterationPerfs: List<IterationPerfPoint>
) {
    when (mode) {
        ChartMode.SINGLE_REPORT -> {
            val (data, labels) = toChartData(snapshots) { it.fps?.toFloat() }
            if (data.none { it != null }) {
                // Fallback: show janky frames as bar if fps is unavailable
                val (junkyData, junkyLabels) = toChartData(snapshots) { it.jankyFrames?.toFloat() }
                PerformanceLineChart(
                    junkyData,
                    junkyLabels,
                    stringResource(R.string.test_chart_janky_frames),
                    stringResource(R.string.test_chart_frame_unit)
                )
            } else {
                PerformanceLineChart(data, labels, stringResource(R.string.test_chart_frame_rate), "fps")
            }
        }
        ChartMode.RUN_AGGREGATE -> {
            val points = iterationChartValues(iterationPerfs) { it.meanFps }
            if (points.none { it != null }) {
                PerformanceLineChart(emptyList(), emptyList(), stringResource(R.string.test_chart_frame_rate), "fps")
            } else {
                PerformanceLineChart(
                    points,
                    iterationPerfs.map { stringResource(R.string.test_chart_iteration, it.iterationIndex + 1) },
                    stringResource(R.string.test_chart_average_frame_rate), "fps"
                )
            }
        }
    }
}

@Composable
private fun NetworkChart(
    mode: ChartMode,
    snapshots: List<PerformanceSnapshot>,
    iterationPerfs: List<IterationPerfPoint>
) {
    when (mode) {
        ChartMode.SINGLE_REPORT -> {
            val points = networkChartSnapshots(snapshots)
            val labels = points.indices.map { (it + 1).toString() }
            val (rxData, txData) = networkChartRates(points)
            val appRx = points.map { it.appUidRxBytes?.div(1048576f) }
            val appTx = points.map { it.appUidTxBytes?.div(1048576f) }
            val appRxRate = points.map { it.appUidRxSpeedKbS?.takeIf(Float::isFinite) }
            val appTxRate = points.map { it.appUidTxSpeedKbS?.takeIf(Float::isFinite) }
            Column {
                DualLineChart(
                    data1 = rxData, data2 = txData, xLabels = labels,
                    title = stringResource(R.string.perf_device_network_speed), yAxisLabel = "KB/s",
                    label1 = stringResource(R.string.test_chart_download), label2 = stringResource(R.string.test_chart_upload)
                )
                if ((appRx + appTx).any { it != null }) {
                    DualLineChart(
                        data1 = appRx, data2 = appTx, xLabels = labels,
                        title = stringResource(R.string.perf_app_traffic_scope), yAxisLabel = "MB",
                        label1 = stringResource(R.string.test_chart_download), label2 = stringResource(R.string.test_chart_upload)
                    )
                }
                if ((appRxRate + appTxRate).any { it != null }) {
                    DualLineChart(
                        data1 = appRxRate, data2 = appTxRate, xLabels = labels,
                        title = stringResource(R.string.perf_app_traffic_speed), yAxisLabel = "KB/s",
                        label1 = stringResource(R.string.test_chart_download), label2 = stringResource(R.string.test_chart_upload)
                    )
                }
            }
        }
        ChartMode.RUN_AGGREGATE -> {
            val rxPoints = iterationChartValues(iterationPerfs) { it.meanRxKbS }
            val txPoints = iterationChartValues(iterationPerfs) { it.meanTxKbS }
            if (rxPoints.none { it != null } && txPoints.none { it != null }) {
                DualLineChart(
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    stringResource(R.string.perf_device_network_speed),
                    "KB/s",
                    stringResource(R.string.test_chart_download),
                    stringResource(R.string.test_chart_upload)
                )
            } else {
                val labels = iterationPerfs.map { stringResource(R.string.test_chart_iteration, it.iterationIndex + 1) }
                DualLineChart(
                    data1 = rxPoints,
                    data2 = txPoints,
                    xLabels = labels,
                    title = stringResource(R.string.perf_device_network_speed_average), yAxisLabel = "KB/s",
                    label1 = stringResource(R.string.test_chart_download), label2 = stringResource(R.string.test_chart_upload)
                )
            }
        }
    }
}

@Composable
private fun BatteryChart(
    mode: ChartMode,
    snapshots: List<PerformanceSnapshot>,
    iterationPerfs: List<IterationPerfPoint>
) {
    when (mode) {
        ChartMode.SINGLE_REPORT -> {
            val (powerData, powerLabels) = toChartData(snapshots) { it.batteryPowerMw }
            if (powerData.any { it != null }) {
                PerformanceLineChart(powerData, powerLabels, stringResource(R.string.test_chart_battery_power), "mW")
            } else {
                // Fall back to battery temperature
                val (tempData, tempLabels) = toChartData(snapshots) { it.batteryTemperatureC }
                PerformanceLineChart(tempData, tempLabels, stringResource(R.string.test_chart_battery_temperature), "°C")
            }
        }
        ChartMode.RUN_AGGREGATE -> {
            val powerPoints = iterationChartValues(iterationPerfs) { it.meanPowerMw }
            if (powerPoints.any { it != null }) {
                PerformanceLineChart(
                    powerPoints,
                    iterationPerfs.map { stringResource(R.string.test_chart_iteration, it.iterationIndex + 1) },
                    stringResource(R.string.test_chart_average_battery_power), "mW"
                )
            } else {
                PerformanceLineChart(emptyList(), emptyList(), stringResource(R.string.test_chart_average_battery_power), "mW")
            }
        }
    }
}
