package com.alipay.pi.testing

import android.os.Process
import android.os.SystemClock

/** Shell-only, test-package-only capability probe; never emits process IDs or raw system data. */
object PerformanceHardwareProbeMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000) { println("SHELL_REQUIRED"); return }
        try {
            fun read(vararg args: String): String {
                val child = ProcessBuilder(*args).redirectErrorStream(true).start()
                return try {
                    val output = StringBuilder()
                    child.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            require(line.length <= 8192 && output.length + line.length < 512 * 1024)
                            output.append(line).append('\n')
                        }
                    }
                    require(child.waitFor() == 0)
                    output.toString()
                } finally { child.destroy() }
            }
            if (args.singleOrNull() == "frame") {
                val startedAt = System.nanoTime()
                val data = read("dumpsys", "gfxinfo", "com.alipay.pi.test", "framestats")
                val finishedAt = System.nanoTime()
                PerformanceCollector.parseGfxSnapshot(data)
                val parsedSummaryAt = System.nanoTime()
                val window = PerformanceCollector.parseFrameWindow(data, null, parsedSummaryAt)
                val parsedWindowAt = System.nanoTime()
                if (window?.fps == null || window.jankPercent == null) println(
                    "FRAME_UNAVAILABLE fps=${window?.fps != null} recent=${window != null} jank=${window?.jankPercent != null}"
                )
                else println("FRAME fps=${window.fps} jank=${window.jankPercent} ageMs=${(parsedSummaryAt - window.latestFrameNs) / 1_000_000} timeValid=${PerformanceCollector.frameSampledAtMs(window.latestFrameNs, parsedSummaryAt, System.currentTimeMillis()) != null}")
                if (window == null) {
                    val delayed = PerformanceCollector.parseFrameWindow(data, null, parsedSummaryAt - 1_000_000_000L)
                    if (delayed?.jankPercent != null) println("FRAME_DELAYED fps=${delayed.fps} jank=${delayed.jankPercent}")
                    var columns = emptyList<String>()
                    var count = 0
                    var valid = 0
                    var newestAgeMs: Long? = null
                    val flags = mutableSetOf<Long>()
                    for (line in data.lineSequence()) {
                        if (line.startsWith("Flags,")) { columns = line.split(','); continue }
                        if (line.startsWith("---PROFILEDATA---")) { columns = emptyList(); continue }
                        if (columns.isEmpty()) continue
                        val fields = line.split(',')
                        fun value(name: String) = fields.getOrNull(columns.indexOf(name))?.toLongOrNull()
                        val flag = value("Flags") ?: continue
                        val start = value("IntendedVsync") ?: continue
                        val end = value("FrameCompleted") ?: continue
                        count++; flags += flag
                        if (flag == 0L && start > 0 && end >= start && end - start <= 10_000_000_000L) {
                            valid++
                            val age = (finishedAt - end) / 1_000_000
                            if (newestAgeMs == null || age < newestAgeMs!!) newestAgeMs = age
                        }
                    }
                    println("FRAME_DEBUG rows=$count valid=$valid flags=${flags.sorted().joinToString("|")} newestAgeMs=$newestAgeMs queryMs=${(finishedAt - startedAt) / 1_000_000} summaryMs=${(parsedSummaryAt - finishedAt) / 1_000_000} windowMs=${(parsedWindowAt - parsedSummaryAt) / 1_000_000}")
                }
                return
            }
            val targets = PerformanceCollector.parseProcesses(read("ps", "-A", "-o", "PID,NAME"), "com.alipay.pi.test")
            val main = targets.singleOrNull { it.second == "com.alipay.pi.test" }?.first
            val worker = targets.singleOrNull { it.second == "com.alipay.pi.test:performance_worker" }?.first
            if (main == null || worker == null) { println("PROCESSES_UNAVAILABLE"); return }
            val state = PerformanceCollector.SamplingState()
            fun cpu(pid: Int) = PerformanceCollector.parseCpuProcSnapshot(read("cat", "/proc/stat", "/proc/$pid/stat"))
            state.cpu(main, cpu(main)); state.cpu(worker, cpu(worker))
            SystemClock.sleep(1_000)
            val mainCpu = state.cpu(main, cpu(main))?.first
            val workerCpu = state.cpu(worker, cpu(worker))?.first
            println(if (mainCpu != null && workerCpu != null && workerCpu > 10f) "CPU_LOAD_OBSERVED" else "CPU_UNAVAILABLE_OR_LOW")
            val status = listOf(main, worker).all { (PerformanceCollector.parseProcessStatus(read("cat", "/proc/$it/status"))?.threadCount ?: 0) > 0 }
            val memory = listOf(main, worker).all { (PerformanceCollector.parseMemorySnapshot(read("dumpsys", "meminfo", it.toString()))?.first ?: 0f) > 0f }
            println(if (status) "PROCESS_STATUS_AVAILABLE" else "PROCESS_STATUS_UNAVAILABLE")
            println(if (memory) "PROCESS_MEMORY_AVAILABLE" else "PROCESS_MEMORY_UNAVAILABLE")
        } catch (_: Exception) { println("PROBE_FAILED") }
    }
}
