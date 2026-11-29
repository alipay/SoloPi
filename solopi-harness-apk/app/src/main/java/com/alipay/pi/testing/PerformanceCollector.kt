package com.alipay.pi.testing

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import com.alipay.pi.data.model.ProcessPerformance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Lightweight performance sampler for the device-under-test, migrated in spirit from SoloPi's
 * `DisplayProvider` / `{CPU,Memory,Fps,Network,Battery}Tools` but rewritten to run with no shell
 * privileges — every data source is either a public Android API or a `dumpsys` subcommand that a
 * normal app can `Runtime.exec` (SoloPi instead required its ADB-over-TCP connection).
 *
 * Delta metrics are isolated per [SamplingSession]. One-shot [sample] calls have no baseline.
 *
 * All parsing is regexp-driven and tolerant: a missing/unexpected dumpsys line degrades to null
 * for that field rather than throwing, so a run never aborts on a per-metric parse glitch.
 */
class PerformanceCollector(
    private val context: Context,
    private val adbManager: AdbManager
) {

    companion object {
        private const val TAG = "PerformanceCollector"
        private val PACKAGE_NAME = Regex("^[A-Za-z0-9_.:]+$")

        internal suspend fun <T> sampleTwoPointWindow(sample: suspend () -> T, wait: suspend () -> Unit): T {
            sample()
            wait()
            return sample()
        }

        internal fun parseCpuSnapshot(output: String, targetPackage: String): Pair<Float?, Float?> {
            val app = Regex("""(?m)^\s*[+-]?([\d.]+)%\s+\d+/${Regex.escape(targetPackage)}:""")
                .find(output)?.groupValues?.get(1)?.toFloatOrNull()
            val total = Regex("""(?m)^\s*[+-]?([\d.]+)%\s+TOTAL:""")
                .find(output)?.groupValues?.get(1)?.toFloatOrNull()
            return app to total
        }

        internal fun parseGfxSnapshot(output: String): Triple<Int?, Int?, Int?> {
            val total = Regex("""Total frames rendered: (\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull()
            val janky = Regex("""Janky frames: (\d+)""").find(output)?.groupValues?.get(1)?.toIntOrNull()
            return Triple(estimateWindowFps(output), janky, total)
        }

        internal data class LegacyFrameEstimate(val fps: Int, val jankyFrames: Int, val maxFrameMs: Int, val jankPercent: Float)
        internal data class FrameWindow(val jankyFrames: Int?, val maxFrameMs: Float, val jankPercent: Float?, val latestFrameNs: Long, val fps: Int?,
                                        val legacy: LegacyFrameEstimate?)
        private data class FrameColumns(val flags: Int, val start: Int, val end: Int, val deadline: Int?, val gpu: Int?)
        private data class ProfileFrame(val start: Long, val end: Long, val hasDeadline: Boolean, val deadline: Long?, val gpu: Long?)
        private data class FrameProfile(val component: String?, val frames: MutableList<ProfileFrame>)

        private fun component(value: String): String? {
            val parts = value.trim().split('/')
            if (parts.size != 2 || !Regex("^[A-Za-z_][A-Za-z0-9_.]*$").matches(parts[0]) ||
                !Regex("^[A-Za-z_.$][A-Za-z0-9_.$]*$").matches(parts[1])) return null
            val name = if (parts[1].startsWith('.')) parts[0] + parts[1] else parts[1]
            return "${parts[0]}/$name"
        }

        private fun resumedActivityLines(output: String): List<String> =
            output.lineSequence().filter { it.contains("topResumedActivity=") }.toList()
                .ifEmpty { output.lineSequence().filter { it.contains("mResumedActivity:") || it.contains("mResumedActivity=") }.toList() }

        internal fun parseForegroundActivity(output: String): String? {
            val pattern = Regex("""\bu\d+\s+([A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+)""")
            val values = resumedActivityLines(output)
                .map { line -> pattern.find(line)?.groupValues?.get(1)?.let(::component) ?: return null }.distinct()
            return values.singleOrNull()
        }

        internal fun parseForegroundProcess(output: String, targetPackage: String): Int? {
            if (parseForegroundActivity(output)?.substringBefore('/') != targetPackage) return null
            val activityId = Regex("""ActivityRecord\{([a-fA-F0-9]+)\s""")
            val resumedId = resumedActivityLines(output)
                .map { activityId.find(it)?.groupValues?.get(1) ?: return null }.distinct().singleOrNull()
                ?: return null
            val historyEntry = Regex("""\bHist\s+#\d+:\s+ActivityRecord\{""")
            val process = Regex("""app=ProcessRecord\{[a-fA-F0-9]+\s+(\d+):([^/\s{}]+)/""")
            val matches = mutableSetOf<Int>()
            var foundResumedActivity = false
            for (line in output.lineSequence()) {
                if (historyEntry.containsMatchIn(line)) {
                    foundResumedActivity = activityId.find(line)?.groupValues?.get(1) == resumedId
                } else if (foundResumedActivity) {
                    val entry = process.find(line) ?: continue
                    val name = entry.groupValues[2]
                    if (name == targetPackage || name.startsWith("$targetPackage:")) {
                        entry.groupValues[1].toIntOrNull()?.takeIf { it > 0 }?.let(matches::add)
                    }
                }
            }
            return matches.singleOrNull()
        }

        internal fun verifiedFrameActivity(before: String?, after: String?, targetPackage: String, windowAvailable: Boolean): String? {
            if (!windowAvailable || before == null || before != after || before.substringBefore('/') != targetPackage) return null
            return safeFrameActivity(before)
        }

        internal fun safeFrameActivity(value: String?): String? = value?.takeIf {
            it.length <= 512 && Regex("^[A-Za-z_][A-Za-z0-9_.]*/[A-Za-z_.$][A-Za-z0-9_.$]*$").matches(it)
        }

        private fun recentFrames(
            output: String,
            nowNs: Long? = null,
            foreground: String? = null,
            minFrameStartNs: Long? = null
        ): List<ProfileFrame> {
            val profiles = mutableListOf<FrameProfile>()
            var columns: FrameColumns? = null
            var current: MutableList<ProfileFrame>? = null
            var window: String? = null
            for (line in output.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("Window:")) window = component(trimmed.removePrefix("Window:"))
                if (trimmed.startsWith("Flags,")) {
                    val names = trimmed.split(',')
                    val flags = names.indexOf("Flags")
                    val start = names.indexOf("IntendedVsync")
                    val end = names.indexOf("FrameCompleted")
                    columns = if (flags >= 0 && start >= 0 && end >= 0) FrameColumns(flags, start, end,
                        names.indexOf("FrameDeadline").takeIf { it >= 0 }, names.indexOf("GpuCompleted").takeIf { it >= 0 }) else null
                    current = if (columns != null) mutableListOf<ProfileFrame>().also { profiles.add(FrameProfile(window, it)) } else null
                    continue
                }
                if (trimmed == "---PROFILEDATA---" || trimmed.startsWith("Window:")) {
                    columns = null
                    current = null
                    continue
                }
                val indexes = columns ?: continue
                val profile = current ?: continue
                val fields = line.trim().split(',')
                if (fields.size <= maxOf(indexes.flags, indexes.start, indexes.end) ||
                    fields[indexes.flags].toLongOrNull() != 0L) continue
                val start = fields[indexes.start].toLongOrNull() ?: continue
                val end = fields[indexes.end].toLongOrNull() ?: continue
                if (start <= 0 || end < start || end - start > 10_000_000_000L ||
                    (minFrameStartNs != null && start < minFrameStartNs)) continue
                fun timestamp(index: Int?): Long? = index?.let { fields.getOrNull(it)?.toLongOrNull() }
                    ?.takeIf { it >= start && it - start <= 10_000_000_000L }
                val deadline = timestamp(indexes.deadline)?.takeIf { it > start }
                val gpu = if (indexes.gpu == null) end else timestamp(indexes.gpu)
                profile.add(ProfileFrame(start, end, indexes.deadline != null, deadline, gpu))
            }
            val frames = profiles.filter { foreground == null || it.component == foreground }
                .map { it.frames.distinctBy { frame -> frame.start to frame.end } }.filter { it.isNotEmpty() }
                .filter { frames -> nowNs == null || frames.maxOf { it.end }.let { it <= nowNs && nowNs - it <= 5_000_000_000L } }
                .maxByOrNull { frames -> frames.maxOf { it.end } } ?: return emptyList()
            val latest = frames.maxOf { it.end }
            return frames.filter { it.end > latest - 1_000_000_000L }
        }

        internal fun parseFrameWindow(output: String, refreshRate: Float?, nowNs: Long? = null,
                                      foreground: String? = null, minFrameStartNs: Long? = null): FrameWindow? {
            val window = recentFrames(output, nowNs, foreground, minFrameStartNs)
            if (window.isEmpty()) return null
            val janky = if (window.first().hasDeadline) {
                if (window.any { it.deadline == null || it.gpu == null }) null
                else window.count { it.gpu!! >= it.deadline!! }
            } else {
                val rate = refreshRate?.takeIf { it > 0f && it.isFinite() }
                rate?.let { window.count { frame -> frame.end - frame.start > 1_000_000_000.0 / it } }
            }
            return FrameWindow(janky, window.maxOf { (it.end - it.start) / 1_000_000f },
                janky?.let { 100f * it / window.size }, window.maxOf { it.end }, fps(window), legacyFrameEstimate(window, refreshRate))
        }

        private fun legacyFrameEstimate(frames: List<ProfileFrame>, refreshRate: Float?): LegacyFrameEstimate? {
            val rate = refreshRate?.takeIf { it.isFinite() && it in 1f..240f } ?: return null
            val latestUs = frames.maxOf { it.end / 1_000 }
            val window = frames.filter { it.start / 1_000 > latestUs - 1_000_000 }
            if (window.isEmpty()) return null
            val periodUs = 1_000_000.0 / rate
            val periods = window.map { kotlin.math.ceil(((it.end / 1_000) - (it.start / 1_000)) / periodUs).toInt() }
            val spent = periods.sum()
            val count = window.size
            val fps = if (spent < rate.toInt()) rate.toInt() - spent + count else count
            val janky = periods.count { it > 1 }
            val maxMs = kotlin.math.ceil(window.maxOf { (it.end / 1_000) - (it.start / 1_000) } / 1_000.0).toInt()
            return LegacyFrameEstimate(fps, janky, maxMs, 100f * janky / count)
        }

        internal fun selectForegroundFrameWindow(output: String, refreshRate: Float?, nowNs: Long, targetPackage: String,
                                                 beforeOutput: String?, afterOutput: String?,
                                                 minFrameStartNs: Long? = null): FrameWindow? {
            if (beforeOutput.isNullOrBlank()) return parseFrameWindow(output, refreshRate, nowNs, minFrameStartNs = minFrameStartNs)
            val before = parseForegroundActivity(beforeOutput) ?: return null
            val after = afterOutput?.let(::parseForegroundActivity)
            if (before != after || before.substringBefore('/') != targetPackage) return null
            return parseFrameWindow(output, refreshRate, nowNs, before, minFrameStartNs)
        }

        internal fun frameSampledAtMs(frameNs: Long, nowNs: Long, wallMs: Long): Long? {
            if (frameNs <= 0 || nowNs < frameNs || nowNs - frameNs > 5_000_000_000L) return null
            val ageMs = (nowNs - frameNs) / 1_000_000L
            return (wallMs - ageMs).takeIf { it > 0 }
        }

        internal fun parseProcesses(output: String, targetPackage: String): List<Pair<Int, String>> = output.lineSequence()
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 2) return@mapNotNull null
                val pid = parts.first().toIntOrNull() ?: return@mapNotNull null
                val name = parts.last()
                if (pid <= 0 || !(name == targetPackage || name.startsWith("$targetPackage:"))) return@mapNotNull null
                pid to name
            }.distinctBy { it.first }.take(32).toList()

        internal data class CpuProcSnapshot(
            val totalTicks: Long,
            val idleTicks: Long,
            val processTicks: Long,
            val startTicks: Long? = null,
            val cpuCount: Int? = null,
            val childTicks: Long? = null
        )

        /** Parse one aggregate /proc/stat line followed by one /proc/<pid>/stat line. */
        internal fun parseCpuProcSnapshot(output: String): CpuProcSnapshot? {
            val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            val totals = parseCpuTotals(lines.asSequence()) ?: return null

            val processLine = lines.firstOrNull { it.firstOrNull()?.isDigit() == true } ?: return null
            val closeParen = processLine.lastIndexOf(") ")
            if (closeParen <= 0) return null
            // Fields after ") " start at proc field 3. Count only this process's utime/stime;
            // cutime/cstime belong to waited-for children and would create false parent spikes.
            val processFields = processLine.substring(closeParen + 2).split(Regex("\\s+"))
            if (processFields.size < 13) return null
            val processTicks = (11..12).sumOf { index ->
                processFields[index].toLongOrNull() ?: return null
            }
            return CpuProcSnapshot(
                totalTicks = totals.first,
                idleTicks = totals.second,
                processTicks = processTicks,
                startTicks = processFields.getOrNull(19)?.toLongOrNull(),
                cpuCount = lines.count { Regex("^cpu[0-9]+\\s").containsMatchIn(it) }.takeIf { it > 0 },
                childTicks = processFields.getOrNull(13)?.toLongOrNull()?.takeIf { it >= 0 }?.let { user ->
                    processFields.getOrNull(14)?.toLongOrNull()?.takeIf { it >= 0 }?.let { system ->
                        runCatching { Math.addExact(user, system) }.getOrNull()
                    }
                }
            )
        }

        private fun parseCpuTotals(lines: Sequence<String>): Pair<Long, Long>? {
            val fields = lines.firstOrNull { it.startsWith("cpu ") }?.split(Regex("\\s+")) ?: return null
            if (fields.size < 8) return null
            val ticks = fields.drop(1).take(7).map { it.toLongOrNull() ?: return null }
            return ticks.sum() to ticks[3]
        }

        internal fun parseProcessStatus(output: String): ProcessStatus? {
            val vmSizeKb = Regex("(?m)^VmSize:\\s+(\\d+)\\s+kB").find(output)
                ?.groupValues?.get(1)?.toLongOrNull()
            val vmRssKb = Regex("(?m)^VmRSS:\\s+(\\d+)\\s+kB").find(output)
                ?.groupValues?.get(1)?.toLongOrNull()
            val threads = Regex("(?m)^Threads:\\s+(\\d+)").find(output)
                ?.groupValues?.get(1)?.toIntOrNull()
            if (vmSizeKb == null && vmRssKb == null && threads == null) return null
            return ProcessStatus(
                vmSizeMb = vmSizeKb?.div(1_024f),
                vmRssMb = vmRssKb?.div(1_024f),
                threadCount = threads
            )
        }

        /** PSS and private dirty are separate: some meminfo formats omit the latter. */
        internal fun parseMemorySnapshot(output: String): Pair<Float, Float?>? {
            val summary = Regex("""(?m)^[ \t]*TOTAL[ \t]+PSS:[ \t]*(\d+)""")
                .find(output)?.groupValues?.get(1)?.toLongOrNull()
            val totalRow = Regex("""(?m)^[ \t]*TOTAL[ \t]+(\d+)[ \t]+(\d+)(?=[ \t]|$)""")
                .find(output)
            val tablePss = totalRow?.groupValues?.get(1)?.toLongOrNull()
            val privateDirty = totalRow?.groupValues?.get(2)?.toLongOrNull()
            val pss = summary ?: tablePss ?: return null
            return pss / 1024f to privateDirty?.div(1024f)
        }

        /** Estimate FPS from valid completed frames in the latest one-second window. */
        internal fun estimateWindowFps(gfxInfo: String): Int? = fps(recentFrames(gfxInfo))

        private fun fps(window: List<ProfileFrame>): Int? {
            val completed = window.map { it.end }.distinct().sorted()
            if (completed.size < 2) return null
            val durationNs = completed.last() - completed.first()
            if (durationNs <= 0L) return null
            return (((completed.size - 1) * 1_000_000_000.0 / durationNs).coerceIn(0.0, 240.0)).toInt()
        }
    }

    data class Snapshot(
        val timestampMs: Long,
        val appPssMb: Float? = null,
        val appPrivateDirtyMb: Float? = null,
        val processVmSizeMb: Float? = null,
        val processVmRssMb: Float? = null,
        val processThreadCount: Int? = null,
        val totalMemMb: Long? = null,
        val availMemMb: Long? = null,
        val appCpuPercent: Float? = null,
        val totalCpuPercent: Float? = null,
        val fps: Int? = null,
        val jankyFrames: Int? = null,
        val totalFrames: Int? = null,
        val windowJankyFrames: Int? = null,
        val windowMaxFrameMs: Float? = null,
        val windowJankPercent: Float? = null,
        val frameSampledAtMs: Long? = null,
        val frameActivity: String? = null,
        val legacyFpsEstimate: Int? = null,
        val legacyJankyFrames: Int? = null,
        val legacyMaxFrameMs: Int? = null,
        val legacyJankPercent: Float? = null,
        val processes: List<ProcessPerformance>? = null,
        val rxSpeedKbS: Float? = null,
        val txSpeedKbS: Float? = null,
        val deviceRxBytes: Long? = null,
        val deviceTxBytes: Long? = null,
        val appUidRxBytes: Long? = null,
        val appUidTxBytes: Long? = null,
        val appUidTrafficSampledAtMs: Long? = null,
        val appUidTrafficPartial: Boolean? = null,
        val appUidTrafficSource: String? = null,
        val appUidRxSpeedKbS: Float? = null,
        val appUidTxSpeedKbS: Float? = null,
        val batteryCurrentMa: Float? = null,
        val batteryVoltageMv: Int? = null,
        val batteryPowerMw: Float? = null,
        val batteryTemperatureC: Float? = null,
        val cpuTemperatureC: Float? = null,
        val collectionMethod: String = "android_api"
    )

    data class ProcessStatus(
        val vmSizeMb: Float? = null,
        val vmRssMb: Float? = null,
        val threadCount: Int? = null
    )

    internal class SamplingState {
        val appTraffic = AppUidTrafficState()
        val wlanTraffic = NamespaceWlanTraffic.Tracker()
        var wlanConnectionGeneration: Long? = null
        val usageQuery = AsyncTrafficQuery<AppUidNetworkStats.Counters>()
        var realtimeTraffic: AppUidRealtimeReader? = null
        var shellTraffic: AppUidShellStatsReader? = null
        var shellUid: Int? = null
        var shellRetryAt: Long = 0
        var realtimeUid: Int? = null
        var realtimeRetryAt: Long = 0
        private var lastRx: Long? = null
        private var lastTx: Long? = null
        private var lastNetworkTime: Long? = null
        private var totalRx = 0L
        private var totalTx = 0L
        private var lastOwnCpu: Pair<Long, Long>? = null
        private var lastDeviceCpu: Pair<Long, Long>? = null
        private val lastCpu = mutableMapOf<Int, CpuProcSnapshot>()
        private val cpuDeviceShares = mutableMapOf<Int, Float>()
        private val cpuSharesWithChildren = mutableMapOf<Int, Float>()

        fun retainPids(pids: Set<Int>) { lastCpu.keys.retainAll(pids); cpuDeviceShares.keys.retainAll(pids); cpuSharesWithChildren.keys.retainAll(pids) }
        fun cpuDeviceShare(pid: Int): Float? = cpuDeviceShares[pid]
        fun cpuShareWithChildren(pid: Int): Float? = cpuSharesWithChildren[pid]

        fun network(rx: Long, tx: Long, timeMs: Long): NetworkDelta? {
            if (rx < 0 || tx < 0) {
                lastRx = null
                lastTx = null
                lastNetworkTime = null
                return null
            }
            val previousRx = lastRx
            val previousTx = lastTx
            val previousTime = lastNetworkTime
            lastRx = rx
            lastTx = tx
            lastNetworkTime = timeMs
            if (previousRx == null || previousTx == null || previousTime == null ||
                timeMs <= previousTime || rx < previousRx || tx < previousTx) {
                return NetworkDelta(null, null, totalRx, totalTx)
            }
            val rxDelta = rx - previousRx
            val txDelta = tx - previousTx
            totalRx += rxDelta
            totalTx += txDelta
            val elapsed = timeMs - previousTime
            return NetworkDelta(rxDelta * 1000f / elapsed / 1024f, txDelta * 1000f / elapsed / 1024f, totalRx, totalTx)
        }

        fun resetOwnCpu() { lastOwnCpu = null }

        fun deviceCpu(output: String?): Float? {
            val previous = lastDeviceCpu
            val current = output?.lineSequence()?.let(::parseCpuTotals)
            lastDeviceCpu = current
            if (previous == null || current == null) return null
            val total = current.first - previous.first
            val idle = current.second - previous.second
            if (total <= 0 || idle !in 0..total) return null
            return (100.0 * (total - idle) / total).toFloat()
        }

        fun ownCpu(cpuMs: Long, elapsedMs: Long): Float? {
            if (cpuMs < 0 || elapsedMs < 0) { lastOwnCpu = null; return null }
            val previous = lastOwnCpu
            lastOwnCpu = cpuMs to elapsedMs
            if (previous == null || cpuMs < previous.first || elapsedMs <= previous.second) return null
            return (100.0 * (cpuMs - previous.first) / (elapsedMs - previous.second)).toFloat()
        }

        fun cpu(pid: Int, current: CpuProcSnapshot?): Pair<Float?, Float?>? {
            if (pid < 0 || current == null) {
                if (pid < 0) { lastCpu.clear(); cpuDeviceShares.clear(); cpuSharesWithChildren.clear() }
                else { lastCpu.remove(pid); cpuDeviceShares.remove(pid); cpuSharesWithChildren.remove(pid) }
                return null
            }
            cpuDeviceShares.remove(pid)
            cpuSharesWithChildren.remove(pid)
            val previous = lastCpu.put(pid, current)
            if (previous == null) return null to null
            if (current.startTicks != null && previous.startTicks != null && current.startTicks != previous.startTicks) return null to null
            val total = current.totalTicks - previous.totalTicks
            val idle = current.idleTicks - previous.idleTicks
            val process = current.processTicks - previous.processTicks
            if (total <= 0 || idle < 0 || idle > total || process < 0) return null to null
            cpuDeviceShares[pid] = (100.0 * process / total).toFloat()
            val child = current.childTicks?.let { value -> previous.childTicks?.let { value - it } }
            if (child != null && child >= 0) {
                cpuSharesWithChildren[pid] = (100.0 * (process.toDouble() + child.toDouble()) / total).toFloat()
            }
            val cpuCount = current.cpuCount?.takeIf { it == previous.cpuCount }
            val appPercent = cpuCount?.let { (100.0 * process * it / total).coerceAtLeast(0.0).toFloat() }
            return appPercent to (100.0 * (total - idle).coerceAtLeast(0) / total).coerceIn(0.0, 100.0).toFloat()
        }
    }

    internal data class NetworkDelta(val rxRate: Float?, val txRate: Float?, val rxBytes: Long, val txBytes: Long)

    inner class SamplingSession internal constructor() : java.io.Closeable {
        private val state = SamplingState()
        private val mutex = Mutex()
        private val localAdb = LocalPerformanceAdb(adbManager)

        suspend fun sample(
            targetPackage: String,
            pid: Int = -1,
            items: Set<String> = PerformanceMetrics.all.toSet(),
            minFrameStartNs: Long? = null,
            includeForegroundProcess: Boolean = false
        ): Snapshot = mutex.withLock {
            if (minFrameStartNs == null && !includeForegroundProcess) {
                sampleInternal(targetPackage, pid, state, items, minFrameStartNs, includeForegroundProcess)
            } else {
                if (localAdb.refresh()) state.realtimeTraffic?.disconnect()
                withContext(localAdb) {
                    sampleInternal(targetPackage, pid, state, items, minFrameStartNs, includeForegroundProcess)
                }
            }
        }

        override fun close() {
            val failure = closePerformanceResources(listOfNotNull(state.realtimeTraffic, state.shellTraffic, localAdb))
            state.usageQuery.cancel()
            if (failure != null) throw failure
        }
    }

    fun newSession(): SamplingSession = SamplingSession()

    /**
     * @param targetPackage the app under test; used for per-process meminfo / gfxinfo.
     * @param pid its PID (looked up via [pidOf]); pass -1 to auto-resolve.
     */
    suspend fun sample(targetPackage: String, pid: Int = -1): Snapshot = newSession().use { it.sample(targetPackage, pid) }

    suspend fun sampleWindow(targetPackage: String, pid: Int = -1): Snapshot {
        val session = newSession()
        return try { sampleTwoPointWindow({ session.sample(targetPackage, pid) }, { delay(1_000L) }) } finally { session.close() }
    }

    private suspend fun sampleInternal(targetPackage: String, pid: Int, state: SamplingState, items: Set<String>,
                                       minFrameStartNs: Long?, includeForegroundProcess: Boolean): Snapshot = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val deviceScope = targetPackage == PerformanceMetrics.DEVICE_TARGET
        val collectProcessMetrics = !deviceScope && items.any { it == "CPU" || it == "Memory" || it == "Status" || it == "Network" }
        val resolvedPid = if (!collectProcessMetrics) -1 else if (pid >= 0) pid else pidOf(targetPackage)
        val trackForeground = includeForegroundProcess && collectProcessMetrics
        val activityOutput = if (trackForeground || "FPS" in items) foregroundActivities(trackForeground) else null
        val foregroundPid = activityOutput?.takeIf { trackForeground }?.let { parseForegroundProcess(it, targetPackage) }

        val mem = if ("Memory" in items) collectMemory(resolvedPid) else null
        val processStatus = if ("Status" in items) collectProcessStatus(resolvedPid) else null
        val cpu = if ("CPU" in items) {
            if (deviceScope) null to collectDeviceCpu(state, allowRollingFallback = minFrameStartNs == null)
            else collectCpu(resolvedPid, targetPackage, state, allowRollingFallback = minFrameStartNs == null)
        } else null
        val gfx = if ("FPS" in items) collectGfx(targetPackage, activityOutput, minFrameStartNs) else null
        val net = if ("Network" in items) collectNetwork(SystemClock.elapsedRealtime(), state) else null
        val appNetwork = if (!deviceScope && "Network" in items) collectAppNetwork(targetPackage, now, SystemClock.elapsedRealtime(), state) else null
        val batt = if ("Battery" in items || "Temperature" in items) collectBattery() else null
        val cpuTemperature = if ("Temperature" in items) {
            CpuThermalProbe.readLocal() ?: if (adbManager.isLocalConnected) {
                kotlinx.coroutines.withTimeoutOrNull(3_000) { adbOutput(CpuThermalProbe.ADB_COMMAND)?.let(CpuThermalProbe::parse) }
            } else null
        } else null
        val processes = if (collectProcessMetrics) {
            collectProcesses(targetPackage, resolvedPid, state, items, mem, processStatus, cpu, foregroundPid)
        } else null

        val local = currentCoroutineContext()[LocalPerformanceAdb]
        Snapshot(
            timestampMs = now,
            appPssMb = mem?.first,
            appPrivateDirtyMb = mem?.second,
            processVmSizeMb = processStatus?.vmSizeMb,
            processVmRssMb = processStatus?.vmRssMb,
            processThreadCount = processStatus?.threadCount,
            totalMemMb = if ("Memory" in items) totalMemMb() else null,
            availMemMb = if ("Memory" in items) availMemMb() else null,
            appCpuPercent = cpu?.first,
            totalCpuPercent = cpu?.second,
            fps = gfx?.summary?.first,
            jankyFrames = gfx?.summary?.second?.takeIf { minFrameStartNs == null },
            totalFrames = gfx?.summary?.third?.takeIf { minFrameStartNs == null },
            windowJankyFrames = gfx?.window?.jankyFrames,
            windowMaxFrameMs = gfx?.window?.maxFrameMs,
            windowJankPercent = gfx?.window?.jankPercent,
            frameSampledAtMs = gfx?.frameSampledAtMs,
            frameActivity = gfx?.frameActivity,
            legacyFpsEstimate = gfx?.window?.legacy?.fps,
            legacyJankyFrames = gfx?.window?.legacy?.jankyFrames,
            legacyMaxFrameMs = gfx?.window?.legacy?.maxFrameMs,
            legacyJankPercent = gfx?.window?.legacy?.jankPercent,
            processes = processes,
            rxSpeedKbS = net?.rxRate,
            txSpeedKbS = net?.txRate,
            deviceRxBytes = net?.rxBytes,
            deviceTxBytes = net?.txBytes,
            appUidRxBytes = appNetwork?.rx,
            appUidTxBytes = appNetwork?.tx,
            appUidTrafficSampledAtMs = appNetwork?.sampledAtMs,
            appUidTrafficPartial = appNetwork?.partial,
            appUidTrafficSource = appNetwork?.source,
            appUidRxSpeedKbS = appNetwork?.rxRateKbS,
            appUidTxSpeedKbS = appNetwork?.txRateKbS,
            batteryCurrentMa = batt?.first.takeIf { "Battery" in items },
            batteryVoltageMv = batt?.second.takeIf { "Battery" in items },
            batteryPowerMw = batt?.third.takeIf { "Battery" in items },
            batteryTemperatureC = batt?.fourth.takeIf { "Temperature" in items },
            cpuTemperatureC = cpuTemperature,
            collectionMethod = if (local?.endpoint != null || (local == null && adbManager.isLocalConnected)) "adb" else "android_api"
        )
    }

    // ---------- PID ----------

    private suspend fun pidOf(pkg: String): Int {
        if (!PACKAGE_NAME.matches(pkg)) return -1
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val processes = try { am?.runningAppProcesses } catch (e: Exception) { null }
        processes?.firstOrNull { it.processName == pkg }?.pid?.let { return it }
        return adbOutput("pidof $pkg")?.trim()?.substringBefore(' ')?.toIntOrNull() ?: -1
    }

    private suspend fun collectProcesses(
        pkg: String, primaryPid: Int, state: SamplingState, items: Set<String>,
        primaryMemory: Pair<Float, Float?>?, primaryStatus: ProcessStatus?, primaryCpu: Pair<Float?, Float?>?,
        foregroundPid: Int?
    ): List<ProcessPerformance>? {
        if (!PACKAGE_NAME.matches(pkg)) return null
        val discovered = adbOutput("ps -A -o PID,NAME")?.let { parseProcesses(it, pkg) }.orEmpty()
        val targets = discovered.ifEmpty { if (primaryPid > 0) listOf(primaryPid to pkg) else emptyList() }
        if (targets.isEmpty()) { if ("Network" in items) state.wlanTraffic.retain(emptySet()); return null }
        val wlan = if ("Network" in items && adbManager.isLocalConnected && discovered.isNotEmpty()) {
            val generation = samplingConnectionGeneration()
            if (generation != state.wlanConnectionGeneration) state.wlanTraffic.retain(emptySet())
            state.wlanConnectionGeneration = generation
            val pids = discovered.map { it.first }
            // Code security: PID values are positive integers obtained from the target-package process list.
            val command = "for p in ${pids.joinToString(" ")}; do echo PID:\$p; cat /proc/\$p/stat; grep -m 1 '^ *wlan0:' /proc/\$p/net/dev; cat /proc/\$p/stat; done"
            val output = kotlinx.coroutines.withTimeoutOrNull(3_000) { adbOutput(command) }
            val after = adbOutput("ps -A -o PID,NAME")?.let { parseProcesses(it, pkg) }.orEmpty().toMap()
            val eligible = if (generation != null && generation == samplingConnectionGeneration())
                discovered.filter { (pid, name) -> after[pid] == name }.mapTo(mutableSetOf()) { it.first } else emptySet()
            output?.let { NamespaceWlanTraffic.parse(it, eligible) }.orEmpty()
        } else { if ("Network" in items) state.wlanConnectionGeneration = null; emptyMap() }
        if ("Network" in items) state.wlanTraffic.retain(wlan.keys)
        val wlanTime = SystemClock.elapsedRealtime()
        val wlanWallTime = System.currentTimeMillis()
        val samples = targets.map { (pid, name) ->
            val memory = if (pid == primaryPid) primaryMemory else if ("Memory" in items) collectMemory(pid) else null
            val status = if (pid == primaryPid) primaryStatus else if ("Status" in items) collectProcessStatus(pid) else null
            val cpu = if (pid == primaryPid) primaryCpu?.first else if ("CPU" in items) collectCpuViaProc(pid, state)?.first else null
            val network = if ("Network" in items) state.wlanTraffic.update(pid, wlan[pid], wlanTime) else null
            ProcessPerformance(pid, name, cpu, memory?.first, memory?.second, status?.vmSizeMb, status?.vmRssMb,
                status?.threadCount, if ("CPU" in items) state.cpuDeviceShare(pid) else null,
                if ("CPU" in items) state.cpuShareWithChildren(pid) else null,
                network?.rxKb, network?.txKb, network?.rxKbS, network?.txKbS, wlanWallTime.takeIf { network != null },
                foreground = pid == foregroundPid)
        }
        state.retainPids(targets.mapTo(mutableSetOf()) { it.first })
        return samples
    }

    // ---------- Memory (dumpsys meminfo <pid>, API-agnostic) ----------

    private suspend fun collectMemory(pid: Int): Pair<Float, Float?>? {
        if (pid < 0) return null
        val parsed = execDumpsys("meminfo $pid")?.let(::parseMemorySnapshot)
        if (parsed != null || pid != android.os.Process.myPid()) return parsed
        return runCatching {
            val info = android.os.Debug.MemoryInfo()
            android.os.Debug.getMemoryInfo(info)
            (info.totalPss / 1024f) to (info.totalPrivateDirty / 1024f)
        }.getOrNull()
    }

    private suspend fun collectProcessStatus(pid: Int): ProcessStatus? {
        if (pid < 0) return null
        val fromAdb = adbOutput(
            "cat /proc/$pid/status | grep -E '^(VmSize|VmRSS|Threads):'"
        )
        if (!fromAdb.isNullOrBlank()) return parseProcessStatus(fromAdb)
        return runCatching { File("/proc/$pid/status").readText() }
            .getOrNull()
            ?.let(::parseProcessStatus)
    }

    private fun totalMemMb(): Long {
        val mi = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return mi.totalMem / (1024 * 1024)
    }

    private fun availMemMb(): Long? {
        return try {
            val mi = ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
            mi.availMem / (1024 * 1024)
        } catch (e: Exception) { null }
    }

    // ---------- CPU (dumpsys cpuinfo) ----------

    private suspend fun collectDeviceCpu(state: SamplingState, allowRollingFallback: Boolean): Float? {
        val usage = state.deviceCpu(adbOutput("grep -m 1 '^cpu ' /proc/stat"))
        return usage ?: if (allowRollingFallback) collectCpuViaDumpsys(PerformanceMetrics.DEVICE_TARGET)?.second else null
    }

    /**
     * Returns (appCpuPercent?, totalCpuPercent?). /proc deltas are authoritative when local ADB
     * is available because low-usage processes may be omitted entirely from dumpsys cpuinfo.
     */
    private suspend fun collectCpu(pid: Int, targetPackage: String, state: SamplingState,
                                   allowRollingFallback: Boolean): Pair<Float?, Float?>? {
        val proc = collectCpuViaProc(pid, state)
        if (!allowRollingFallback || (proc?.first != null && proc.second != null)) return proc
        val dumpsys = collectCpuViaDumpsys(targetPackage)
        return when {
            proc == null -> dumpsys
            dumpsys == null -> proc
            else -> (proc.first ?: dumpsys.first) to (proc.second ?: dumpsys.second)
        }
    }

    private suspend fun collectCpuViaProc(pid: Int, state: SamplingState): Pair<Float?, Float?>? {
        if (pid < 0) { state.resetOwnCpu(); return null }
        if (!adbManager.isLocalConnected) {
            state.cpu(-1, null)
            return if (pid == android.os.Process.myPid()) {
                state.ownCpu(android.os.Process.getElapsedCpuTime(), SystemClock.elapsedRealtime()) to null
            } else { state.resetOwnCpu(); null }
        }
        state.resetOwnCpu()
        val output = adbOutput("grep -E '^cpu([0-9]+)?[[:space:]]' /proc/stat; cat /proc/$pid/stat")
        return state.cpu(pid, output?.let(::parseCpuProcSnapshot))
    }

    /** Returns (appCpuPercent?, totalCpuPercent?) — fallback from dumpsys cpuinfo text. */
    private suspend fun collectCpuViaDumpsys(targetPackage: String): Pair<Float?, Float?>? {
        val filtered = targetPackage.takeIf { PACKAGE_NAME.matches(it) }?.let { pkg ->
            val escaped = pkg.replace(".", "\\.")
            adbOutput("dumpsys cpuinfo | grep -E '/$escaped:|TOTAL:'")
        }
        val out = filtered?.takeIf { it.isNotBlank() } ?: execDumpsys("cpuinfo") ?: return null
        return parseCpuSnapshot(out, targetPackage)
    }

    // ---------- Graphics (dumpsys gfxinfo, simplified janky-frame summary) ----------

    /** Returns (fps?, jankyFrames?, totalFrames?). fps null when gfxinfo lacks framestats. */
    private data class GfxSnapshot(val summary: Triple<Int?, Int?, Int?>, val window: FrameWindow?, val frameSampledAtMs: Long?, val frameActivity: String?)

    private suspend fun foregroundActivities(includeProcesses: Boolean) = adbOutput(
        if (includeProcesses)
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity|Hist[[:space:]]+#[0-9]+: ActivityRecord|app=ProcessRecord'"
        else "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'"
    )

    private suspend fun collectGfx(pkg: String, activityOutput: String?, minFrameStartNs: Long?): GfxSnapshot? {
        if (!PACKAGE_NAME.matches(pkg)) return null
        val activityBefore = activityOutput?.let(::parseForegroundActivity)
        val filtered = adbOutput(
            "dumpsys gfxinfo $pkg framestats | grep -E '^(Total frames rendered:|Janky frames:|Window:|---PROFILEDATA---|Flags,|[0-9]+,)'"
        )
        val out = filtered?.takeIf { it.isNotBlank() } ?: execDumpsys("gfxinfo $pkg framestats") ?: return null
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
        val refreshRate = displayManager?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate
        val summary = parseGfxSnapshot(out)
        val nowNs = System.nanoTime()
        val activityAfter = if (activityBefore != null) foregroundActivities(false) else null
        val window = selectForegroundFrameWindow(out, refreshRate, nowNs, pkg, activityOutput, activityAfter, minFrameStartNs)
        val sampledAt = window?.let { frameSampledAtMs(it.latestFrameNs, nowNs, System.currentTimeMillis()) }
        return GfxSnapshot(summary.copy(first = if (sampledAt == null) null else window?.fps),
            window.takeIf { sampledAt != null }, sampledAt,
            verifiedFrameActivity(activityBefore, activityAfter?.let(::parseForegroundActivity), pkg, sampledAt != null))
    }

    // ---------- Network (TrafficStats global; rate needs two samples) ----------

    private fun collectNetwork(now: Long, state: SamplingState): NetworkDelta? {
        val rx = try { android.net.TrafficStats.getTotalRxBytes() } catch (e: Exception) { -1L }
        val tx = try { android.net.TrafficStats.getTotalTxBytes() } catch (e: Exception) { -1L }
        return state.network(rx, tx, now)
    }

    @Suppress("DEPRECATION")
    private suspend fun collectAppNetwork(pkg: String, wallMs: Long, elapsedMs: Long, state: SamplingState): AppUidTrafficState.Sample? {
        val app = if (PACKAGE_NAME.matches(pkg)) runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.getOrNull() else null
        val uid = app?.uid
        if (uid == null) {
            state.realtimeTraffic?.disconnect()
            state.usageQuery.cancel()
            return state.appTraffic.update(-1, null, elapsedMs, wallMs)
        }
        if (state.realtimeUid != uid || elapsedMs < state.realtimeRetryAt - 30_000L) {
            state.realtimeUid = uid
            state.realtimeRetryAt = 0
        }
        if (state.shellUid != uid || elapsedMs < state.shellRetryAt - 30_000L) {
            state.shellUid = uid
            state.shellRetryAt = 0
        }
        val local = currentCoroutineContext()[LocalPerformanceAdb]
        val openStream = if (local == null) adbManager::openLocalHelperStream else local::open
        val eligible = adbManager.isLocalConnected && (app.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!eligible) state.realtimeTraffic?.disconnect()
        var failedRealtime = false
        if (eligible && elapsedMs >= state.realtimeRetryAt) {
            if (!state.appTraffic.shouldRead(uid, elapsedMs, AppUidTrafficState.REALTIME_QUERY_INTERVAL_MS)) return state.appTraffic.cached(uid)
            val reader = state.realtimeTraffic ?: AppUidRealtimeReader(context, adbManager, openStream).also { state.realtimeTraffic = it }
            val counters = reader.read(pkg, uid)
            val readElapsed = SystemClock.elapsedRealtime()
            val readWall = System.currentTimeMillis()
            if (counters != null) {
                state.usageQuery.cancel()
                return state.appTraffic.update(uid, counters, readElapsed, readWall, AppUidTrafficState.SOURCE_REALTIME)
            }
            state.appTraffic.update(uid, null, readElapsed, readWall, AppUidTrafficState.SOURCE_REALTIME)
            state.realtimeRetryAt = readElapsed + 30_000L
            failedRealtime = true
        }
        if (adbManager.isLocalConnected && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && elapsedMs >= state.shellRetryAt) {
            if (!state.appTraffic.shouldRead(uid, elapsedMs, AppUidTrafficState.REALTIME_QUERY_INTERVAL_MS)) return state.appTraffic.cached(uid)
            val reader = state.shellTraffic ?: AppUidShellStatsReader(adbManager, openStream).also { state.shellTraffic = it }
            val counters = reader.read(uid)
            val readElapsed = SystemClock.elapsedRealtime()
            val readWall = System.currentTimeMillis()
            if (counters != null) {
                state.usageQuery.cancel()
                return state.appTraffic.update(uid, counters, readElapsed, readWall, AppUidTrafficState.SOURCE_SHELL_STATS)
            }
            state.appTraffic.update(uid, null, readElapsed, readWall, AppUidTrafficState.SOURCE_SHELL_STATS)
            state.shellRetryAt = readElapsed + 30_000L
            failedRealtime = true
        }
        if (!AppUidNetworkStats.hasUsageAccess(context)) {
            state.usageQuery.cancel()
            return state.appTraffic.update(uid, null, SystemClock.elapsedRealtime(), System.currentTimeMillis())
        }
        val cached = state.appTraffic.cached(uid)
        if (!failedRealtime && cached?.source == AppUidTrafficState.SOURCE_USAGE && !state.appTraffic.shouldRead(uid, elapsedMs)) return cached
        val now = System.currentTimeMillis()
        return when (val query = AppUidNetworkStats.poll(state.usageQuery, context, uid, now)) {
            is AsyncTrafficQuery.Result.Pending -> cached?.takeIf { it.source == AppUidTrafficState.SOURCE_USAGE }
                ?: state.appTraffic.update(uid, null, SystemClock.elapsedRealtime(), now)
            is AsyncTrafficQuery.Result.Ready -> state.appTraffic.update(uid, query.value, SystemClock.elapsedRealtime(), query.sampledAtMs)
        }
    }

    // ---------- Battery (BatteryManager API; no privileges) ----------

    private fun collectBattery(): Quadruple<Float?, Int?, Float?, Float?>? {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
        val currentMa = try {
            val ua = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (ua != Long.MIN_VALUE) ua / 1000f else null
        } catch (e: Exception) { null }
        // Voltage / temperature require the sticky ACTION_BATTERY_CHANGED broadcast; read synchronously.
        val filter = android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
        val sticky = context.registerReceiver(null, filter)
        val voltageMv = sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it >= 0 }
        val tempC = sticky?.takeIf { it.hasExtra(BatteryManager.EXTRA_TEMPERATURE) }
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }
            ?.let { it / 10f }
        val powerMw = if (currentMa != null && voltageMv != null) currentMa * voltageMv / 1000f else null
        return Quadruple(currentMa, voltageMv, powerMw, tempC)
    }

    // ---------- dumpsys exec ----------

    private suspend fun execDumpsys(args: String): String? {
        adbOutput("dumpsys $args")?.takeIf { it.isNotBlank() }?.let { return it }
        return try {
            val proc = ProcessBuilder("dumpsys", *args.split(" ").toTypedArray()).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
                        var line = r.readLine()
                        var n = 0
                        while (line != null && n < 4000) { sb.append(line).append('\n'); line = r.readLine(); n++ }
                    }
                } catch (_: java.io.IOException) {
                    // The process stream is closed when the timeout expires.
                }
            }
            reader.isDaemon = true
            reader.start()
            try {
                if (!runInterruptible { proc.waitFor(5, TimeUnit.SECONDS) }) return null
                runInterruptible { reader.join(500) }
                if (reader.isAlive) null else sb.toString()
            } finally {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "dumpsys $args failed: ${e.message}")
            null
        }
    }

    private suspend fun adbOutput(command: String): String? {
        currentCoroutineContext()[LocalPerformanceAdb]?.let { return it.shell(command) }
        val result = adbManager.withStableConnection(localOnly = true) { adbManager.executeShell(command) } ?: return null
        return when (result) {
            is AdbResult.Success -> result.output
            is AdbResult.Error -> {
                Log.w(TAG, "ADB performance command failed: $command: ${result.message}")
                null
            }
        }
    }

    private suspend fun samplingConnectionGeneration(): Long? {
        val local = currentCoroutineContext()[LocalPerformanceAdb]
        return if (local == null) adbManager.localConnectionGeneration() else local.endpoint?.generation
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
