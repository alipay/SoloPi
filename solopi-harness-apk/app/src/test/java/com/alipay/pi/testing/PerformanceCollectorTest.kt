package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlinx.coroutines.runBlocking

class PerformanceCollectorTest {
    @Test fun onlyTheResumedActivityCanIdentifyItsProcess() {
        val dump = """
            topResumedActivity=ActivityRecord{fa2 u0 com.example.target/.Shared t41}
            * Hist #0: ActivityRecord{ab1 u0 com.example.target/.Shared t40}
                app=ProcessRecord{156 101:com.example.target/u0a116}
            * Hist #0: ActivityRecord{fa2 u0 com.example.target/.Shared t41}
                app=ProcessRecord{285 205:com.example.target:worker/u0a116}
        """.trimIndent()
        assertEquals(205, PerformanceCollector.parseForegroundProcess(dump, "com.example.target"))
        assertEquals(205, PerformanceCollector.parseForegroundProcess(dump.replace("Hist #", "Hist  #"), "com.example.target"))
        assertNull(PerformanceCollector.parseForegroundProcess(dump, "com.example.other"))
        assertNull(PerformanceCollector.parseForegroundProcess(dump.replace("fa2 u0", "cd3 u0").replaceFirst("cd3 u0", "fa2 u0"),
            "com.example.target"))
    }

    @Test fun frameSpanningPreviewBoundaryIsExcluded() {
        val frames = """
            Flags,IntendedVsync,FrameCompleted
            0,100000000,140000000
            0,150000000,160000000
        """.trimIndent()
        val window = requireNotNull(PerformanceCollector.parseFrameWindow(frames, 60f, minFrameStartNs = 120_000_000L))
        assertEquals(10f, window.maxFrameMs, 0.001f)
        assertEquals(0, window.jankyFrames)
    }

    @org.junit.Test fun samplingDelayAccountsForCollectionDuration() {
        org.junit.Assert.assertEquals(3000L, performanceSamplingDelay(3000, 0))
        org.junit.Assert.assertEquals(1800L, performanceSamplingDelay(3000, 1200))
        org.junit.Assert.assertEquals(0L, performanceSamplingDelay(3000, 4000))
    }
    @Test fun invalidCpuIdleDeltaDoesNotProduceAValidSample() {
        val state = PerformanceCollector.SamplingState()
        state.cpu(123, PerformanceCollector.Companion.CpuProcSnapshot(100, 20, 10, startTicks = 1, cpuCount = 2, childTicks = 0))
        val invalid = state.cpu(123, PerformanceCollector.Companion.CpuProcSnapshot(110, 35, 11, startTicks = 1, cpuCount = 2, childTicks = 0))
        assertEquals(null to null, invalid)
        assertNull(state.cpuDeviceShare(123))
        assertNull(state.cpuShareWithChildren(123))
        val recovered = state.cpu(123, PerformanceCollector.Companion.CpuProcSnapshot(120, 40, 12, startTicks = 1, cpuCount = 2, childTicks = 0))
        org.junit.Assert.assertNotNull(recovered?.second)
    }
    @org.junit.Test fun legacyMetricListProvidesSourceProtocolFieldsAndLocalizedNames() {
        val english = PerformanceMetrics.legacyItems("en")
        org.junit.Assert.assertEquals(PerformanceMetrics.all, english.map { it["key"] })
        org.junit.Assert.assertTrue(english.all { it.keys == setOf("key", "name", "permissions", "tip", "trigger") })
        org.junit.Assert.assertEquals("Frame Rate", english.single { it["key"] == "FPS" }["name"])
        org.junit.Assert.assertEquals(listOf("android.settings.ACCESSIBILITY_SETTINGS"), english.single { it["key"] == "Response" }["permissions"])
        org.junit.Assert.assertEquals("清零", english.single { it["key"] == "Network" }["trigger"])
        org.junit.Assert.assertEquals("内存", PerformanceMetrics.legacyItems("zh-CN").single { it["key"] == "Memory" }["name"])
        org.junit.Assert.assertEquals("記憶體", PerformanceMetrics.legacyItems("zh-TW").single { it["key"] == "Memory" }["name"])
    }

    @Test fun ownProcessCpuUsesMonotonicDeltasAndResetsOnInvalidSamples() {
        val state = PerformanceCollector.SamplingState()
        assertNull(state.ownCpu(100, 1000))
        assertEquals(25f, state.ownCpu(350, 2000)!!, 0.001f)
        assertEquals(200f, state.ownCpu(2350, 3000)!!, 0.001f)
        assertNull(state.ownCpu(10, 4000))
        assertEquals(10f, state.ownCpu(110, 5000)!!, 0.001f)
        assertNull(state.ownCpu(120, 5000))
        state.resetOwnCpu()
        assertNull(state.ownCpu(200, 6000))
        assertNull(state.ownCpu(-1, 7000))
        assertNull(state.ownCpu(300, 8000))
    }

    @Test
    fun `two point window collects baseline waits and returns second sample`() = runBlocking {
        val calls = mutableListOf<String>()
        var next = 0
        val result = PerformanceCollector.sampleTwoPointWindow(
            sample = { calls += "sample"; ++next },
            wait = { calls += "wait" }
        )
        assertEquals(2, result)
        assertEquals(listOf("sample", "wait", "sample"), calls)
    }

    @Test
    fun `metric selection defaults to all and rejects unknown or empty selections`() {
        assertEquals(PerformanceMetrics.all.toSet(), PerformanceMetrics.parse(null))
        assertEquals(setOf("CPU", "Network"), PerformanceMetrics.parse("CPU,Network,CPU"))
        assertEquals(setOf("CPU", "Memory"), PerformanceMetrics.parse("cpu, Memory"))
        assertEquals(PerformanceMetrics.all.toSet(), PerformanceMetrics.parse("CPU,内存,进程状态,帧率,网络,电池,温度(BETA),响应耗时"))
        assertEquals(PerformanceMetrics.all.toSet(), PerformanceMetrics.parse("CPU,記憶體,處理程序狀態,影格率,網路,電池,溫度 (BETA),回應時間"))
        assertEquals(setOf("Response", "FPS", "Status", "Temperature"), PerformanceMetrics.parse("response time,Frame Rate,Process Status,Temperature(BETA)"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { PerformanceMetrics.parse("") }
        assertEquals(setOf("CPU"), PerformanceMetrics.parse("CPU,"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { PerformanceMetrics.parse("CPU,", requireNonEmptyEntries = true) }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { PerformanceMetrics.parse("CPU,Unknown") }
    }

    @Test
    fun `network baselines are isolated and counter resets do not fabricate rates`() {
        val first = PerformanceCollector.SamplingState()
        val second = PerformanceCollector.SamplingState()
        assertNull(first.network(1000, 2000, 1000)?.rxRate)
        assertNull(second.network(3000, 4000, 1500)?.rxRate)
        val sample = first.network(2024, 4048, 2000)!!
        assertEquals(1f, sample.rxRate!!, 0.001f)
        assertEquals(2f, sample.txRate!!, 0.001f)
        assertEquals(1024L, sample.rxBytes)
        assertEquals(2048L, sample.txBytes)
        assertNull(first.network(1, 2, 3000)?.rxRate)
        val afterReset = first.network(1025, 1026, 4000)!!
        assertEquals(1f, afterReset.rxRate!!, 0.001f)
        assertEquals(2048L, afterReset.rxBytes)
        assertEquals(1f, second.network(4024, 5024, 2500)!!.rxRate!!, 0.001f)
    }

    @Test
    fun `cpu baseline resets when process changes or counters move backwards`() {
        val state = PerformanceCollector.SamplingState()
        fun cpu(total: Long, idle: Long, process: Long) =
            PerformanceCollector.Companion.CpuProcSnapshot(total, idle, process, cpuCount = 1)
        assertNull(state.cpu(1, cpu(100, 40, 10))?.first)
        assertEquals(10f, state.cpu(1, cpu(200, 90, 20))!!.first!!, 0.001f)
        assertNull(state.cpu(2, cpu(300, 140, 30))?.first)
        assertNull(state.cpu(2, cpu(10, 1, 1))?.first)
        assertEquals(10f, state.cpu(2, cpu(110, 51, 11))!!.first!!, 0.001f)
    }

    @Test
    fun `cpu handles interleaved processes and pid reuse`() {
        val state = PerformanceCollector.SamplingState()
        fun cpu(total: Long, process: Long, start: Long) =
            PerformanceCollector.Companion.CpuProcSnapshot(total, total / 2, process, start, cpuCount = 1)
        assertNull(state.cpu(10, cpu(100, 10, 1))?.first)
        assertNull(state.cpu(11, cpu(100, 20, 2))?.first)
        assertEquals(10f, state.cpu(10, cpu(200, 20, 1))!!.first!!, 0.001f)
        assertEquals(20f, state.cpu(11, cpu(200, 40, 2))!!.first!!, 0.001f)
        assertNull(state.cpu(10, cpu(300, 30, 3))?.first)
    }

    @Test
    fun `process cpu uses single core percentage for multi core samples`() {
        val state = PerformanceCollector.SamplingState()
        fun cpu(total: Long, process: Long, cores: Int?) =
            PerformanceCollector.Companion.CpuProcSnapshot(total, total / 2, process, startTicks = 1, cpuCount = cores)
        assertNull(state.cpu(1, cpu(1000, 100, 4))?.first)
        assertNull(state.cpuDeviceShare(1))
        val fullCore = state.cpu(1, cpu(1400, 200, 4))!!
        assertEquals(100f, fullCore.first!!, 0.001f)
        assertEquals(25f, state.cpuDeviceShare(1)!!, 0.001f)
        assertEquals(50f, fullCore.second!!, 0.001f)
        assertEquals(200f, state.cpu(1, cpu(1800, 400, 4))!!.first!!, 0.001f)
        assertNull(state.cpu(1, cpu(2200, 500, 3))?.first)
        assertNull(state.cpu(1, cpu(2600, 600, null))?.first)
        assertEquals(25f, state.cpuDeviceShare(1)!!, 0.001f)
        assertNull(state.cpu(1, cpu(3000, 700, 3))?.first)
        assertEquals(75f, state.cpu(1, cpu(3400, 800, 3))!!.first!!, 0.001f)
        state.cpu(1, null)
        assertNull(state.cpuDeviceShare(1))
    }

    @Test
    fun `session exit reflects explicit stop and unexpected interruption`() {
        assertEquals(com.alipay.pi.data.db.PerformanceSessionStatus.COMPLETED to null, performanceSessionExit(true))
        assertEquals(
            com.alipay.pi.data.db.PerformanceSessionStatus.INTERRUPTED to "Collection service was interrupted",
            performanceSessionExit(false)
        )
    }

    @Test
    fun `frame window excludes stale invalid and flagged frames`() {
        val output = """
            Flags,IntendedVsync,a,b,c,d,e,f,g,h,i,j,k,FrameCompleted
            0,1000000000,0,0,0,0,0,0,0,0,0,0,0,1010000000,0
            0,1100000000,0,0,0,0,0,0,0,0,0,0,0,1130000000,0
            1,1200000000,0,0,0,0,0,0,0,0,0,0,0,1300000000,0
        """.trimIndent()
        val result = PerformanceCollector.parseFrameWindow(output, 60f, 1_200_000_000L)!!
        assertEquals(1, result.jankyFrames)
        assertEquals(30f, result.maxFrameMs, 0.001f)
        assertEquals(50f, result.jankPercent!!, 0.001f)
        val delayed = PerformanceCollector.parseFrameWindow(output, 60f, 4_000_000_000L)!!
        assertEquals(1_130_000_000L, delayed.latestFrameNs)
        assertEquals(7_130L, PerformanceCollector.frameSampledAtMs(delayed.latestFrameNs, 4_000_000_000L, 10_000L))
        assertNull(PerformanceCollector.parseFrameWindow(output, 60f, 7_000_000_000L))
        assertNull(PerformanceCollector.parseFrameWindow(output, 60f, 900_000_000L))
        assertNull(PerformanceCollector.frameSampledAtMs(delayed.latestFrameNs, 1_000_000_000L, 10_000L))
        assertNull(PerformanceCollector.frameSampledAtMs(delayed.latestFrameNs, 7_000_000_000L, 10_000L))
    }

    @Test
    fun `process discovery includes only target and its named subprocesses`() {
        val output = """
            PID NAME
            10 com.example.app
            11 com.example.app:worker
            12 com.example.app.other
            13 com.example.other
        """.trimIndent()
        assertEquals(listOf(10 to "com.example.app", 11 to "com.example.app:worker"),
            PerformanceCollector.parseProcesses(output, "com.example.app"))
    }

    @Test
    fun `parses Android 16 signed zero app cpu`() {
        val output = """
            +0% 13358/com.alipay.pi: 0% user + 0% kernel
            22% TOTAL: 10% user + 8.6% kernel + 0.1% iowait
        """.trimIndent()

        val result = PerformanceCollector.parseCpuSnapshot(output, "com.alipay.pi")

        assertEquals(0f, result.first)
        assertEquals(22f, result.second)
    }

    @Test
    fun `parses filtered gfx summary and estimates fps`() {
        val output = """
            Total frames rendered: 4
            Janky frames: 1 (25.00%)
            Flags,IntendedVsync,a,b,c,d,e,f,g,h,i,j,k,FrameCompleted
            0,1,0,0,0,0,0,0,0,0,0,0,0,1000000000,0,0,0
            0,2,0,0,0,0,0,0,0,0,0,0,0,1016666667,0,0,0
            0,3,0,0,0,0,0,0,0,0,0,0,0,1033333334,0,0,0
            0,4,0,0,0,0,0,0,0,0,0,0,0,1050000001,0,0,0
        """.trimIndent()

        val result = PerformanceCollector.parseGfxSnapshot(output)

        assertEquals(59, result.first)
        assertEquals(1, result.second)
        assertEquals(4, result.third)
    }

    @Test
    fun `fps uses only valid frames in latest one second`() {
        val output = """
            Flags,IntendedVsync,a,b,c,d,e,f,g,h,i,j,k,FrameCompleted
            0,1199000000,0,0,0,0,0,0,0,0,0,0,0,1200000000
            0,1299000000,0,0,0,0,0,0,0,0,0,0,0,1300000000
            0,2099000000,0,0,0,0,0,0,0,0,0,0,0,2100000000
            0,2199000000,0,0,0,0,0,0,0,0,0,0,0,2200000000
            0,2299000000,0,0,0,0,0,0,0,0,0,0,0,2300000000
            1,2899000000,0,0,0,0,0,0,0,0,0,0,0,2900000000
            0,0,0,0,0,0,0,0,0,0,0,0,0,3000000000
        """.trimIndent()
        assertEquals(10, PerformanceCollector.estimateWindowFps(output))
        assertNull(PerformanceCollector.estimateWindowFps("0,100,0,0,0,0,0,0,0,0,0,0,0,200"))
    }

    @Test
    fun `frame profiles use named columns and do not combine different windows`() {
        val output = """
            Window: first
            ---PROFILEDATA---
            Flags,FrameTimelineVsyncId,IntendedVsync,SyncStart,FrameCompleted
            0,1,990000000,0,1000000000
            0,2,1090000000,0,1100000000
            0,3,1190000000,0,1200000000
            ---PROFILEDATA---
            Window: popup
            ---PROFILEDATA---
            Flags,FrameTimelineVsyncId,IntendedVsync,SyncStart,FrameCompleted
            0,4,1040000000,0,1050000000
            0,5,1120000000,0,1150000000
            0,6,1240000000,0,1250000000
            ---PROFILEDATA---
        """.trimIndent()
        assertEquals(10, PerformanceCollector.estimateWindowFps(output))
        val window = PerformanceCollector.parseFrameWindow(output, 60f, 1_300_000_000L)!!
        assertEquals(1, window.jankyFrames)
        assertEquals(30f, window.maxFrameMs, 0.001f)
        assertEquals(100f / 3f, window.jankPercent!!, 0.001f)
        assertNull(PerformanceCollector.estimateWindowFps("Flags,IntendedVsync,Unknown\n0,100,200"))
    }

    @Test
    fun `foreground activity selects its exact profile instead of a newer other window`() {
        val foreground = PerformanceCollector.parseForegroundActivity(
            "topResumedActivity=ActivityRecord{123 u0 org.example/.HomeActivity t42}"
        )
        assertEquals("org.example/org.example.HomeActivity", foreground)
        val output = """
            Window: org.example/org.example.HomeActivity
            ---PROFILEDATA---
            Flags,IntendedVsync,FrameCompleted
            0,990000000,1000000000
            0,1090000000,1100000000
            ---PROFILEDATA---
            Window: org.example/.OtherActivity
            ---PROFILEDATA---
            Flags,IntendedVsync,FrameCompleted
            0,1190000000,1200000000
            0,1290000000,1300000000
            ---PROFILEDATA---
        """.trimIndent()
        assertEquals(1_100_000_000L, PerformanceCollector.parseFrameWindow(output, 60f, 1_400_000_000L, foreground)!!.latestFrameNs)
        assertEquals(1_300_000_000L, PerformanceCollector.parseFrameWindow(output, 60f, 1_400_000_000L)!!.latestFrameNs)
        assertNull(PerformanceCollector.parseFrameWindow(output, 60f, 1_400_000_000L, "org.example/org.example.MissingActivity"))
        assertNull(PerformanceCollector.parseForegroundActivity("topResumedActivity=ActivityRecord{123 u0 org.example/.Home t1}\n" +
            "topResumedActivity=ActivityRecord{456 u0 org.example/.Other t2}"))
        assertEquals("org.example/org.example.Home", PerformanceCollector.parseForegroundActivity(
            "mResumedActivity: ActivityRecord{123 u0 org.example/.Home t1}"))
        val home = "topResumedActivity=ActivityRecord{123 u0 org.example/.HomeActivity t1}"
        val other = "topResumedActivity=ActivityRecord{456 u0 org.example/.OtherActivity t2}"
        assertEquals(1_100_000_000L, PerformanceCollector.selectForegroundFrameWindow(output, 60f, 1_400_000_000L, "org.example", home, home)!!.latestFrameNs)
        assertNull(PerformanceCollector.selectForegroundFrameWindow(output, 60f, 1_400_000_000L, "org.example", home, other))
        assertNull(PerformanceCollector.selectForegroundFrameWindow(output, 60f, 1_400_000_000L, "other.package", home, home))
        assertNull(PerformanceCollector.selectForegroundFrameWindow(output, 60f, 1_400_000_000L, "org.example", "$home\n$other", home))
        assertEquals(1_300_000_000L, PerformanceCollector.selectForegroundFrameWindow(output, 60f, 1_400_000_000L, "org.example", null, null)!!.latestFrameNs)
        assertEquals(foreground, PerformanceCollector.verifiedFrameActivity(foreground, foreground, "org.example", true))
        assertNull(PerformanceCollector.verifiedFrameActivity(foreground, "org.example/org.example.OtherActivity", "org.example", true))
        assertNull(PerformanceCollector.verifiedFrameActivity(foreground, foreground, "other.package", true))
        assertNull(PerformanceCollector.verifiedFrameActivity(foreground, foreground, "org.example", false))
        assertNull(PerformanceCollector.verifiedFrameActivity(null, null, "org.example", true))
        assertNull(PerformanceCollector.safeFrameActivity("=cmd/unsafe"))
    }

    @Test
    fun `legacy style frame estimates use refresh periods and stay separate from deadline jank`() {
        val output = """
            Flags,IntendedVsync,FrameDeadline,FrameCompleted,GpuCompleted
            0,1000000000,1033333333,1010000000,1009000000
            0,1100000000,1133333333,1130000000,1129000000
            0,1200000000,1233333333,1250000000,1249000000
        """.trimIndent()
        val window = PerformanceCollector.parseFrameWindow(output, 60f, 1_300_000_000L)!!
        assertEquals(1, window.jankyFrames)
        assertEquals(57, window.legacy!!.fps)
        assertEquals(2, window.legacy.jankyFrames)
        assertEquals(50, window.legacy.maxFrameMs)
        assertEquals(200f / 3f, window.legacy.jankPercent, 0.001f)
        assertNull(PerformanceCollector.parseFrameWindow(output, null, 1_300_000_000L)!!.legacy)
    }

    @Test
    fun `fps and source time use the same eligible window when another window is in the future`() {
        val output = """
            Window: current
            ---PROFILEDATA---
            Flags,IntendedVsync,FrameCompleted
            0,990000000,1000000000
            0,1090000000,1100000000
            ---PROFILEDATA---
            Window: future
            ---PROFILEDATA---
            Flags,IntendedVsync,FrameCompleted
            0,2990000000,3000000000
            0,3000000000,3010000000
            ---PROFILEDATA---
        """.trimIndent()
        assertEquals(100, PerformanceCollector.estimateWindowFps(output))
        val eligible = PerformanceCollector.parseFrameWindow(output, 60f, 2_000_000_000L)!!
        assertEquals(10, eligible.fps)
        assertEquals(1_100_000_000L, eligible.latestFrameNs)
    }

    @Test
    fun `frame deadlines distinguish normal duration from missed gpu deadline`() {
        val output = """
            Flags,IntendedVsync,FrameDeadline,FrameCompleted,GpuCompleted
            0,1000000000,1033333333,1020000000,1019000000
            0,1100000000,1133333333,1140000000,1141000000
        """.trimIndent()
        val result = PerformanceCollector.parseFrameWindow(output, null, 1_200_000_000L)!!
        assertEquals(1, result.jankyFrames)
        assertEquals(50f, result.jankPercent!!, 0.001f)
        assertEquals(40f, result.maxFrameMs, 0.001f)
        assertEquals(8, PerformanceCollector.estimateWindowFps(output))
    }

    @Test
    fun `invalid deadline or gpu completion preserves fps without inventing jank`() {
        val base = """
            Flags,IntendedVsync,FrameDeadline,FrameCompleted,GpuCompleted
            0,1000000000,1033333333,1020000000,1019000000
            0,1100000000,%s,1120000000,%s
        """.trimIndent()
        for (output in listOf(base.format("0", "1119000000"), base.format("1133333333", "0"))) {
            val result = PerformanceCollector.parseFrameWindow(output, 60f, 1_200_000_000L)!!
            assertNull(result.jankyFrames)
            assertNull(result.jankPercent)
            assertEquals(20f, result.maxFrameMs, 0.001f)
            assertEquals(10, PerformanceCollector.estimateWindowFps(output))
        }
        val withoutGpu = """
            Flags,IntendedVsync,FrameDeadline,FrameCompleted
            0,1000000000,1033333333,1020000000
            0,1100000000,1133333333,1140000000
        """.trimIndent()
        assertEquals(1, PerformanceCollector.parseFrameWindow(withoutGpu, null)!!.jankyFrames)
        val legacy = """
            Flags,IntendedVsync,FrameCompleted
            0,1000000000,1020000000
            0,1100000000,1120000000
        """.trimIndent()
        val noRefresh = PerformanceCollector.parseFrameWindow(legacy, null)!!
        assertNull(noRefresh.jankyFrames)
        assertNull(noRefresh.jankPercent)
        assertEquals(10, PerformanceCollector.estimateWindowFps(legacy))
    }

    @Test
    fun `parses aggregate and process cpu ticks with spaces in process name`() {
        val output = """
            cpu  100 20 30 400 50 6 7 0 0 0
            cpu0 25 5 7 100 12 1 1 0 0 0
            cpu1 25 5 7 100 12 1 1 0 0 0
            cpu2 25 5 7 100 12 1 1 0 0 0
            cpu3 25 5 9 100 14 3 4 0 0 0
            1234 (com.example app) S 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17
        """.trimIndent()

        val result = PerformanceCollector.parseCpuProcSnapshot(output)

        assertEquals(613L, result?.totalTicks)
        assertEquals(400L, result?.idleTicks)
        assertEquals(23L, result?.processTicks)
        assertEquals(4, result?.cpuCount)
    }

    @Test
    fun `waited child cpu is not attributed to its parent`() {
        fun sample(total: Int, childTicks: Int) = PerformanceCollector.parseCpuProcSnapshot("""
            cpu $total 0 0 100 0 0 0
            cpu0 $total 0 0 100 0 0 0
            1234 (parent) S 1 2 3 4 5 6 7 8 9 10 11 12 $childTicks 0 15 16 17 18 19
        """.trimIndent())!!
        val state = PerformanceCollector.SamplingState()
        assertNull(state.cpu(1234, sample(100, 0))?.first)
        assertEquals(0f, state.cpu(1234, sample(200, 100))!!.first!!, 0.001f)
        assertEquals(100f, state.cpuShareWithChildren(1234)!!, 0.001f)
        state.cpu(1234, sample(300, 50))
        assertNull(state.cpuShareWithChildren(1234))
    }

    @Test
    fun `parses process virtual resident memory and thread count`() {
        val output = """
            Name:   example
            VmSize:  1048576 kB
            VmRSS:     65536 kB
            Threads:       42
        """.trimIndent()

        val result = PerformanceCollector.parseProcessStatus(output)

        assertEquals(1024f, result?.vmSizeMb)
        assertEquals(64f, result?.vmRssMb)
        assertEquals(42, result?.threadCount)
    }

    @Test
    fun `memory parser keeps private dirty unavailable when summary has no table`() {
        val summaryOnly = PerformanceCollector.parseMemorySnapshot("  TOTAL PSS:  51200   TOTAL RSS: 80000")!!
        assertEquals(50f, summaryOnly.first, 0.001f)
        assertNull(summaryOnly.second)
        val legacy = PerformanceCollector.parseMemorySnapshot("  TOTAL  51200  20480  0  0")!!
        assertEquals(50f, legacy.first, 0.001f)
        assertEquals(20f, legacy.second!!, 0.001f)
        val modern = PerformanceCollector.parseMemorySnapshot("  TOTAL  49152  10240  0\n  TOTAL PSS: 51200")!!
        assertEquals(50f, modern.first, 0.001f)
        assertEquals(10f, modern.second!!, 0.001f)
        assertNull(PerformanceCollector.parseMemorySnapshot("TOTAL PSS: unavailable\nTOTAL SWAP PSS: 9"))
    }
}
