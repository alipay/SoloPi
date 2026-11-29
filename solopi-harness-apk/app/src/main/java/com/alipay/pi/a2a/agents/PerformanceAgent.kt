package com.alipay.pi.a2a.agents

import android.content.Context
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.a2a.A2ATask
import com.alipay.pi.a2a.A2ATaskHandler
import com.alipay.pi.a2a.A2ATaskResult
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.testing.PerformanceCollector
import com.google.gson.JsonObject

/**
 * Performance specialist: collects device performance snapshots or aggregates per-run perf across
 * iterations. Deterministic — no LLM. Two intents:
 *  - "sample": take a live [PerformanceCollector] sample for a target package (the standalone
 *    real-time probe the Dispatcher may poll during orchestration).
 *  - "aggregate": read a TestRun's already-collected per-iteration snapshots and return the
 *    mean/peak aggregate via [TestRepository.aggregatePerf].
 */
class PerformanceAgent(
    private val context: Context,
    private val testRepository: TestRepository,
    private val performanceCollector: PerformanceCollector
) : A2ATaskHandler {

    override val agentId = A2ARole.PERFORMANCE
    override val card = A2AAgentCard(
        id = A2ARole.PERFORMANCE, name = "性能采集 Agent", role = A2ARole.PERFORMANCE,
        description = "采集内存/CPU/帧率/网络/电池性能数据，确定性，无需 LLM",
        capabilities = listOf("perf_sample", "perf_aggregate"),
        isLocal = true
    )

    override suspend fun handle(task: A2ATask): A2ATaskResult = when (task.intent) {
        "sample" -> sample(task)
        "aggregate" -> aggregate(task)
        else -> A2ATaskResult.fail("Performance: unknown intent '${task.intent}'")
    }

    private suspend fun sample(task: A2ATask): A2ATaskResult {
        val pkg = task.payload.get("package")?.asString
            ?: context.packageName
        return try {
            val snap = performanceCollector.sampleWindow(pkg)
            val data = JsonObject().apply {
                addProperty("timestampMs", snap.timestampMs)
                addProperty("appPssMb", snap.appPssMb)
                addProperty("totalMemMb", snap.totalMemMb)
                addProperty("availMemMb", snap.availMemMb)
                addProperty("appCpuPercent", snap.appCpuPercent)
                addProperty("totalCpuPercent", snap.totalCpuPercent)
                addProperty("fps", snap.fps)
                addProperty("jankyFrames", snap.jankyFrames)
                addProperty("windowJankyFrames", snap.windowJankyFrames)
                addProperty("windowMaxFrameMs", snap.windowMaxFrameMs)
                addProperty("windowJankPercent", snap.windowJankPercent)
                addProperty("frameSampledAtMs", snap.frameSampledAtMs)
                addProperty("frameActivity", snap.frameActivity)
                addProperty("legacyFpsEstimate", snap.legacyFpsEstimate)
                addProperty("legacyJankyFrames", snap.legacyJankyFrames)
                addProperty("legacyMaxFrameMs", snap.legacyMaxFrameMs)
                addProperty("legacyJankPercent", snap.legacyJankPercent)
                add("processes", com.google.gson.Gson().toJsonTree(snap.processes))
                addProperty("rxSpeedKbS", snap.rxSpeedKbS)
                addProperty("txSpeedKbS", snap.txSpeedKbS)
                addProperty("networkScope", "device")
                addProperty("deviceRxBytes", snap.deviceRxBytes)
                addProperty("deviceTxBytes", snap.deviceTxBytes)
                addProperty("batteryPowerMw", snap.batteryPowerMw)
                addProperty("batteryTemperatureC", snap.batteryTemperatureC)
                addProperty("cpuTemperatureC", snap.cpuTemperatureC)
                addProperty("collectionMethod", snap.collectionMethod)
            }
            A2ATaskResult.ok("性能采样完成：PSS=${snap.appPssMb}MB CPU=${snap.appCpuPercent}% FPS=${snap.fps}", data)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            A2ATaskResult.fail("perf sample: ${e.message}")
        }
    }

    private suspend fun aggregate(task: A2ATask): A2ATaskResult {
        val runId = task.payload.get("runId")?.asString
            ?: return A2ATaskResult.fail("aggregate: runId required")
        val reports = testRepository.getReportsByRun(runId)
        if (reports.isEmpty()) return A2ATaskResult.fail("aggregate: no reports for run $runId")
        val perf = testRepository.aggregatePerf(reports)
        val data = JsonObject().apply {
            addProperty("sampleCount", perf.sampleCount)
            addProperty("appPssMbMean", perf.appPssMbMean)
            addProperty("appPssMbPeak", perf.appPssMbPeak)
            addProperty("appCpuPercentMean", perf.appCpuPercentMean)
            addProperty("fpsMean", perf.fpsMean)
            addProperty("fpsMin", perf.fpsMin)
            addProperty("rxSpeedKbSPeak", perf.rxSpeedKbSPeak)
            addProperty("batteryPowerMwMean", perf.batteryPowerMwMean)
            addProperty("jankyFramesTotal", perf.jankyFramesTotal)
        }
        return A2ATaskResult.ok("聚合性能：${perf.sampleCount} 采样点，PSS均值${perf.appPssMbMean}MB", data)
    }
}
