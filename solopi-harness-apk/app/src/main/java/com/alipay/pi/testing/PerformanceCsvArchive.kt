package com.alipay.pi.testing

import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceResetEventEntity
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.deviceUsedMemoryMb
import com.alipay.pi.data.model.ProcessPerformance
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** An explicit export of measured values; nulls are not converted to zero. */
internal object PerformanceCsvArchive {
    private data class Metric(val name: String, val unit: String, val source: String,
        val time: (PerformanceSnapshot) -> Long = { it.timestampMs },
        val value: (PerformanceSnapshot) -> Number?)
    private data class ProcessMetric(val name: String, val unit: String, val source: String,
        val time: (PerformanceSnapshot, ProcessPerformance) -> Long = { sample, _ -> sample.timestampMs },
        val value: (ProcessPerformance) -> Number?)
    private val frameTime: (PerformanceSnapshot) -> Long = { it.frameSampledAtMs ?: it.timestampMs }
    private val uidTime: (PerformanceSnapshot) -> Long = { it.appUidTrafficSampledAtMs ?: it.timestampMs }
    private val metrics = listOf(
        Metric("appPss", "MB", "Memory") { it.appPssMb },
        Metric("appPrivateDirty", "MB", "Memory") { it.appPrivateDirtyMb },
        Metric("processVmSize", "MB", "Status") { it.processVmSizeMb },
        Metric("processVmRss", "MB", "Status") { it.processVmRssMb },
        Metric("processThreadCount", "count", "Status") { it.processThreadCount },
        Metric("totalMemory", "MB", "Memory") { it.totalMemMb },
        Metric("availableMemory", "MB", "Memory") { it.availMemMb },
        Metric("deviceUsedMemory", "MB", "Memory") { it.deviceUsedMemoryMb() },
        Metric("appCpu", "percent", "CPU") { it.appCpuPercent },
        Metric("deviceCpu", "percent", "CPU") { it.totalCpuPercent },
        Metric("windowFpsEstimate", "fps", "FPS", frameTime) { it.fps },
        Metric("jankyFrames", "count", "FPS") { it.jankyFrames },
        Metric("totalFrames", "count", "FPS") { it.totalFrames },
        Metric("windowJankyFramesEstimate", "count", "FPS", frameTime) { it.windowJankyFrames },
        Metric("windowMaxFrame", "ms", "FPS", frameTime) { it.windowMaxFrameMs },
        Metric("windowJankEstimate", "percent", "FPS", frameTime) { it.windowJankPercent },
        Metric("legacyFpsEstimate", "fps", "FPS", frameTime) { it.legacyFpsEstimate },
        Metric("legacyJankyFrames", "count", "FPS", frameTime) { it.legacyJankyFrames },
        Metric("legacyMaxFrame", "ms", "FPS", frameTime) { it.legacyMaxFrameMs },
        Metric("legacyJankPercent", "percent", "FPS", frameTime) { it.legacyJankPercent },
        Metric("deviceRxSpeed", "KBps", "Network") { it.rxSpeedKbS },
        Metric("deviceTxSpeed", "KBps", "Network") { it.txSpeedKbS },
        Metric("deviceRx", "bytes", "Network") { it.deviceRxBytes },
        Metric("deviceTx", "bytes", "Network") { it.deviceTxBytes },
        Metric("appUidRx", "bytes", "Network", uidTime) { it.appUidRxBytes },
        Metric("appUidTx", "bytes", "Network", uidTime) { it.appUidTxBytes },
        Metric("appUidRxSpeed", "KBps", "Network", uidTime) { it.appUidRxSpeedKbS },
        Metric("appUidTxSpeed", "KBps", "Network", uidTime) { it.appUidTxSpeedKbS },
        Metric("batteryCurrent", "mA", "Battery") { it.batteryCurrentMa },
        Metric("batteryVoltage", "mV", "Battery") { it.batteryVoltageMv },
        Metric("batteryPower", "mW", "Battery") { it.batteryPowerMw },
        Metric("batteryDischargeCurrent", "mA", "Battery") { it.batteryCurrentMa?.let { value -> -value } },
        Metric("batteryDischargePower", "mW", "Battery") { it.batteryPowerMw?.let { value -> -value } },
        Metric("batteryTemperature", "C", "Temperature") { it.batteryTemperatureC },
        Metric("cpuTemperature", "C", "Temperature") { it.cpuTemperatureC }
    )
    private val processMetrics = listOf(
        ProcessMetric("cpu", "percent", "CPU") { it.cpuPercent },
        ProcessMetric("cpuDeviceShare", "percent", "CPU") { it.cpuDeviceSharePercent },
        ProcessMetric("cpuDeviceShareWithChildren", "percent", "CPU") { it.cpuDeviceShareWithChildrenPercent },
        ProcessMetric("pss", "MB", "Memory") { it.pssMb },
        ProcessMetric("privateDirty", "MB", "Memory") { it.privateDirtyMb },
        ProcessMetric("vmSize", "MB", "Status") { it.vmSizeMb },
        ProcessMetric("vmRss", "MB", "Status") { it.vmRssMb },
        ProcessMetric("threadCount", "count", "Status") { it.threadCount },
        ProcessMetric("wlanNamespaceRx", "KB", "Network", { s, p -> p.wlanNamespaceSampledAtMs ?: s.timestampMs }) { it.wlanNamespaceRxKb },
        ProcessMetric("wlanNamespaceTx", "KB", "Network", { s, p -> p.wlanNamespaceSampledAtMs ?: s.timestampMs }) { it.wlanNamespaceTxKb },
        ProcessMetric("wlanNamespaceRxSpeed", "KBps", "Network", { s, p -> p.wlanNamespaceSampledAtMs ?: s.timestampMs }) { it.wlanNamespaceRxKbS },
        ProcessMetric("wlanNamespaceTxSpeed", "KBps", "Network", { s, p -> p.wlanNamespaceSampledAtMs ?: s.timestampMs }) { it.wlanNamespaceTxKbS }
    )

    fun write(output: OutputStream, session: PerformanceSessionEntity, samples: List<PerformanceSnapshot>,
              responses: List<PerformanceResponseEventEntity>, json: String,
              resetEvents: List<PerformanceResetEventEntity> = emptyList()) {
        require(resetEvents.all { it.sessionId == session.id })
        val batteryPoints = requireNotNull(PerformanceResetSegments.split(samples, resetEvents, "Battery")) {
            "Cannot order battery samples around reset boundaries"
        }
        val networkPoints = requireNotNull(PerformanceResetSegments.split(samples, resetEvents, "Network")) {
            "Cannot order network samples around reset boundaries"
        }
        val hasNetworkReset = resetEvents.any { it.metric == "Network" }
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("session.json"))
            zip.write(json.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            val end = session.endedAt ?: maxOf(session.startedAt, samples.maxOfOrNull { it.timestampMs } ?: session.startedAt,
                responses.maxOfOrNull { it.clickedAtMs } ?: session.startedAt)
            fun writeMetric(name: String, unit: String, source: String, values: List<Pair<Long, Number>>, extras: List<String?>? = null) {
                if (values.isEmpty()) return
                require(extras == null || extras.size == values.size)
                zip.putNextEntry(ZipEntry("${name}_${source}_${session.startedAt}_${end}.csv"))
                val writer = zip.writer(Charsets.UTF_8)
                writer.write("RecordTime,$name($unit),extra,SimpleTime\n")
                for (index in values.indices.sortedBy { values[it].first }) {
                    val (timestamp, value) = values[index]
                    val extra = PerformanceCollector.safeFrameActivity(extras?.get(index)).orEmpty()
                    writer.write("$timestamp,$value,$extra,${(timestamp - session.startedAt) / 1000.0}\n")
                }
                writer.flush()
                zip.closeEntry()
            }
            for (metric in metrics) {
                val values = samples.mapNotNull { sample -> metric.value(sample)?.takeIf(::finite)?.let {
                    (metric.time(sample) to it) to sample.frameActivity
                } }
                val frameMetric = metric.source == "FPS" && metric.name !in setOf("jankyFrames", "totalFrames")
                writeMetric(metric.name, metric.unit, metric.source, values.map { it.first },
                    if (frameMetric) values.map { it.second } else null)
            }
            fun cumulativeAverage(value: (PerformanceSnapshot) -> Float?): List<Pair<Long, Number>> {
                return PerformanceResetSegments.averages(batteryPoints, value).mapNotNull { result ->
                    result.value?.let { result.point.sample.timestampMs to it }
                }
            }
            writeMetric("batteryAverageCurrent", "mA", "Battery", cumulativeAverage { it.batteryCurrentMa })
            writeMetric("batteryAveragePower", "mW", "Battery", cumulativeAverage { it.batteryPowerMw })
            writeMetric("batteryDischargeAverageCurrent", "mA", "Battery", cumulativeAverage { it.batteryCurrentMa?.let { current -> -current } })
            writeMetric("batteryDischargeAveragePower", "mW", "Battery", cumulativeAverage { it.batteryPowerMw?.let { power -> -power } })
            writeMetric("responseTime", "ms", "Response", responses.map { it.clickedAtMs to it.responseTimeMs })
            writeMetric("refreshTime", "ms", "Response", responses.map { it.clickedAtMs to it.refreshTimeMs })
            fun sessionDeviceTraffic(value: (PerformanceSnapshot) -> Long?): Pair<List<Pair<Long, Number>>, JsonObject> {
                if (hasNetworkReset) {
                    val points = PerformanceResetSegments.cumulativeBytes(networkPoints, value)
                    val values = points.mapNotNull { result -> result.value?.let { result.point.sample.timestampMs to (it / 1024.0) } }
                    val resets = points.filter { it.point.beginsEpoch }.map { it.point.sample.timestampMs }
                    var observed = false
                    var incomplete = false
                    points.forEach { result ->
                        if (result.point.beginsEpoch) observed = false
                        val valid = value(result.point.sample)?.let { it >= 0 } == true
                        if (!valid && observed) incomplete = true
                        if (valid && result.value == null) incomplete = true
                        if (valid) observed = true
                    }
                    return values to JsonObject().apply {
                        addProperty("available", values.isNotEmpty())
                        addProperty("resetAware", true)
                        add("firstSampleAfterResetMs", JsonArray().apply { resets.forEach { add(it) } })
                        addProperty("counterUnavailable", incomplete)
                    }
                }
                var baseline: Long? = null
                var previous: Long? = null
                var reset = false
                var gap = false
                var firstTimestamp: Long? = null
                var resetTimestamp: Long? = null
                val values = networkPoints.mapNotNull { point ->
                    val sample = point.sample
                    val current = value(sample)?.takeIf { it >= 0 }
                    if (current == null) {
                        if (previous != null) gap = true
                        return@mapNotNull null
                    }
                    if (reset || gap) return@mapNotNull null
                    if (previous != null && current < previous!!) { reset = true; resetTimestamp = sample.timestampMs; return@mapNotNull null }
                    if (baseline == null) { baseline = current; firstTimestamp = sample.timestampMs }
                    previous = current
                    sample.timestampMs to ((current - baseline!!) / 1024.0)
                }
                return values to JsonObject().apply {
                    addProperty("available", firstTimestamp != null)
                    firstTimestamp?.let { addProperty("baselineTimestampMs", it) }
                    addProperty("counterReset", reset)
                    addProperty("counterUnavailable", gap)
                    resetTimestamp?.let { addProperty("resetTimestampMs", it) }
                }
            }
            val rx = sessionDeviceTraffic { it.deviceRxBytes }
            val tx = sessionDeviceTraffic { it.deviceTxBytes }
            writeMetric("sessionDeviceRx", "KB", "Network", rx.first)
            writeMetric("sessionDeviceTx", "KB", "Network", tx.first)
            if (rx.first.isNotEmpty() || tx.first.isNotEmpty()) {
                val status = JsonObject().apply { addProperty("schemaVersion", 1); add("rx", rx.second); add("tx", tx.second) }
                zip.putNextEntry(ZipEntry("network-counter-status.json"))
                zip.write(status.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            fun uidTraffic(value: (PerformanceSnapshot) -> Long?): List<Pair<Long, Number>> =
                PerformanceResetSegments.cumulativeBytes(networkPoints, value).mapNotNull { result ->
                    result.value?.let { uidTime(result.point.sample) to it }
                }
            val uidPrefix = if (hasNetworkReset) "resetAppUid" else "sessionAppUid"
            writeMetric("${uidPrefix}Rx", "bytes", "Network", uidTraffic { it.appUidRxBytes })
            writeMetric("${uidPrefix}Tx", "bytes", "Network", uidTraffic { it.appUidTxBytes })
            // Code security: do not put process-supplied names into ZIP paths or CSV cells.
            val processes = samples.flatMap { it.processes.orEmpty() }.filter { it.pid > 0 }
                .map { it.pid to it.name }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
            if (processes.isNotEmpty()) {
                val index = JsonObject().apply {
                    addProperty("schemaVersion", 1)
                    add("processes", JsonArray().apply {
                        processes.forEachIndexed { position, (pid, name) ->
                            add(JsonObject().apply {
                                addProperty("id", "pid${pid}p$position")
                                addProperty("pid", pid)
                                addProperty("name", name)
                            })
                        }
                    })
                }
                zip.putNextEntry(ZipEntry("processes.json"))
                zip.write(index.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            for ((index, identity) in processes.withIndex()) for (metric in processMetrics) {
                writeMetric("pid${identity.first}p${index}-${metric.name}", metric.unit, metric.source, samples.mapNotNull { sample ->
                    sample.processes.orEmpty().singleOrNull { it.pid == identity.first && it.name == identity.second }?.let { process ->
                        metric.value(process)?.takeIf(::finite)?.let { metric.time(sample, process) to it }
                    }
                })
            }
            if (hasNetworkReset) for ((index, identity) in processes.withIndex()) {
                fun process(sample: PerformanceSnapshot): ProcessPerformance? =
                    sample.processes.orEmpty().singleOrNull { it.pid == identity.first && it.name == identity.second }
                fun processTraffic(value: (ProcessPerformance) -> Float?): List<Pair<Long, Number>> =
                    PerformanceResetSegments.cumulativeFloats(networkPoints) { sample -> process(sample)?.let(value) }
                        .mapNotNull { result -> result.value?.let { amount ->
                            val sample = result.point.sample
                            (process(sample)?.wlanNamespaceSampledAtMs ?: sample.timestampMs) to amount
                        } }
                writeMetric("pid${identity.first}p$index-resetWlanNamespaceRx", "KB", "Network", processTraffic { it.wlanNamespaceRxKb })
                writeMetric("pid${identity.first}p$index-resetWlanNamespaceTx", "KB", "Network", processTraffic { it.wlanNamespaceTxKb })
            }
        }
    }

    private fun finite(value: Number): Boolean = when (value) {
        is Float -> value.isFinite()
        is Double -> value.isFinite()
        else -> true
    }
}
