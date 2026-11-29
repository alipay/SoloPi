package com.alipay.pi.testing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.google.gson.Gson
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LegacyPerformanceSchemeInstrumentedTest {
    @Test fun performancePageReopensRunningOverlay() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val dao = dependencies.database().performanceSessionDao()
        assertEquals(null, dao.getRunning())
        val id = "overlay-page-${UUID.randomUUID()}"
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        fun clickText(root: android.view.accessibility.AccessibilityNodeInfo?, label: String): Boolean {
            if (root == null) return false
            if (root.text?.toString() == label) {
                if (root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return true
                var parent = root.parent
                while (parent != null) {
                    val current = parent
                    try {
                        if (current.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return true
                        parent = current.parent
                    } finally { current.recycle() }
                }
            }
            for (i in 0 until root.childCount) {
                val child = root.getChild(i) ?: continue
                try { if (clickText(child, label)) return true } finally { child.recycle() }
            }
            return false
        }
        fun findOverlay(click: Boolean): Boolean = automation.windows.any { window ->
            val root = window.root
            try {
                val label = app.getString(com.alipay.pi.R.string.perf_overlay_close)
                if (click) clickText(root, label) else root?.findAccessibilityNodeInfosByText(label)?.let { nodes ->
                    val found = nodes.isNotEmpty(); nodes.forEach { it.recycle() }; found
                } == true
            } finally { root?.recycle(); window.recycle() }
        }
        suspend fun clickShow() = kotlinx.coroutines.withTimeout(15_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val clicked = try { clickText(root, app.getString(com.alipay.pi.R.string.perf_overlay_show)) } finally { root?.recycle() }
                if (clicked) break
                automation.executeShellCommand("input swipe 500 1500 500 1100 450").use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
                delay(300)
            }
        }
        try {
            val start = dependencies.workflow().executeProtected("solopi://startaction/performance?action=start&mode=normal&targetApp=${app.packageName}&items=CPU&sessionId=$id")
            assertTrue(start.message, start.success)
            InstrumentationRegistry.getInstrumentation().startActivitySync(android.content.Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "performance").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            clickShow()
            kotlinx.coroutines.withTimeout(10_000) { while (!findOverlay(false)) delay(100) }
            assertTrue(findOverlay(true))
            kotlinx.coroutines.withTimeout(10_000) { while (findOverlay(false)) delay(100) }
            clickShow()
            kotlinx.coroutines.withTimeout(10_000) { while (!findOverlay(false)) delay(100) }
            assertEquals("running", dao.getById(id)?.status)
            val stop = dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&mode=normal&sessionId=$id")
            assertTrue(stop.message, stop.success)
        } finally {
            if (dao.getRunning()?.id == id) dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&mode=normal&sessionId=$id")
            dao.delete(id)
        }
    }
    @Test fun runningSessionCanShowCloseAndReopenOverlay() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val dao = dependencies.database().performanceSessionDao()
        assertEquals(null, dao.getRunning())
        val id = "overlay-reopen-${UUID.randomUUID()}"
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        fun findClose(click: Boolean): Boolean = automation.windows.any { window ->
            val root = window.root
            try {
                val matches = root?.findAccessibilityNodeInfosByText(app.getString(com.alipay.pi.R.string.perf_overlay_close)).orEmpty()
                val found = matches.any { node -> if (click) node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) else true }
                matches.forEach { it.recycle() }
                found
            } finally { root?.recycle(); window.recycle() }
        }
        try {
            val start = dependencies.workflow().executeProtected("solopi://startaction/performance?action=start&mode=normal&targetApp=${app.packageName}&items=CPU&sessionId=$id")
            assertTrue(start.message, start.success)
            PerformanceSessionService.showOverlay(app, id)
            kotlinx.coroutines.withTimeout(10_000) { while (!findClose(false)) delay(100) }
            assertTrue(findClose(true))
            kotlinx.coroutines.withTimeout(10_000) { while (findClose(false)) delay(100) }
            PerformanceSessionService.showOverlay(app, id)
            kotlinx.coroutines.withTimeout(10_000) { while (!findClose(false)) delay(100) }
            assertEquals("running", dao.getById(id)?.status)
            val stop = dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&mode=normal&sessionId=$id")
            assertTrue(stop.message, stop.success)
            kotlinx.coroutines.withTimeout(10_000) { while (findClose(false)) delay(100) }
        } finally {
            if (dao.getRunning()?.id == id) dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&mode=normal&sessionId=$id")
            dao.delete(id)
        }
    }
    @Test fun realFpsChartFixture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("disposableRealFpsChart") == "1")
        val fixtureId = requireNotNull(args.getString("fixtureId"))
        require(UUID.fromString(fixtureId).toString() == fixtureId)
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        require(port in 1..65535)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as com.alipay.pi.QwenPawApplication
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val database = dependencies.database()
        val repository = PerformanceSessionRepository(database.performanceSessionDao(), database.performanceSampleDao(), database.performanceResponseEventDao(), Gson(), database.performanceResetEventDao())
        val id = "legacy-fps-chart-$fixtureId"
        if (args.getString("stage") == "cleanup") {
            val session = repository.getSession(id)
            if (session != null) {
                check(session.targetPackage == "com.alipay.pi.test" && session.status == "completed")
                repository.deleteSession(id)
            }
            return@runBlocking
        }
        check(repository.getSession(id) == null)
        var complete = false
        try {
            kotlinx.coroutines.withTimeout(15_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", port)
                    if (!app.adbManager.isLocalConnected) delay(250)
                }
            }
            app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.testing.PerformanceFrameFixtureActivity")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(1_000)
            val start = dependencies.workflow().executeProtected("solopi://startaction/performance?action=start&mode=normal&targetApp=com.alipay.pi.test" +
                "&items=FPS&sampling_policy=legacy_per_metric&intervalMs=1000&sessionId=$id")
            assertTrue(start.message, start.success)
            kotlinx.coroutines.withTimeout(20_000) {
                while (repository.getSnapshots(id).count { it.legacyFpsEstimate != null && it.legacyJankyFrames != null &&
                        it.legacyMaxFrameMs != null && it.legacyJankPercent != null } < 2) delay(250)
            }
            val stop = dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&sessionId=$id")
            assertTrue(stop.message, stop.success)
            assertEquals("completed", repository.getSession(id)?.status)
            complete = true
        } finally {
            if (database.performanceSessionDao().getRunning()?.id == id)
                dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&sessionId=$id")
            if (!complete) repository.deleteSession(id)
            app.adbManager.disconnect()
        }
    }
    @Test fun cleanupRealChartFixture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("disposableRealChart") == "1")
        val fixtureId = requireNotNull(args.getString("fixtureId"))
        require(UUID.fromString(fixtureId).toString() == fixtureId)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val database = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).database()
        val repository = PerformanceSessionRepository(database.performanceSessionDao(), database.performanceSampleDao(), database.performanceResponseEventDao(), Gson(), database.performanceResetEventDao())
        val id = "legacy-chart-$fixtureId"
        val session = repository.getSession(id)
        if (session != null) {
            check(session.targetPackage == app.packageName && session.status == "completed")
            repository.deleteSession(id)
        }
    }
    @Test fun legacyNetworkSessionPersistsNamespaceCounters() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("localAdbPort")?.toIntOrNull()
        org.junit.Assume.assumeTrue(args.getString("disposableWlanFixture") == "1" && port != null && port in 1..65535)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as com.alipay.pi.QwenPawApplication
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val database = dependencies.database()
        val repository = PerformanceSessionRepository(database.performanceSessionDao(), database.performanceSampleDao(), database.performanceResponseEventDao(), Gson(), database.performanceResetEventDao())
        val id = "wlan-session-${UUID.randomUUID()}"
        assertEquals(null, database.performanceSessionDao().getRunning())
        try {
            kotlinx.coroutines.withTimeout(15_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", port!!)
                    if (!app.adbManager.isLocalConnected) delay(250)
                }
            }
            app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.testing.PerformanceFrameFixtureActivity")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(700)
            val start = dependencies.workflow().executeProtected("solopi://startaction/performance?action=start&mode=normal&targetApp=com.alipay.pi.test" +
                "&items=Network&sampling_policy=legacy_per_metric&sessionId=$id")
            assertTrue(start.message, start.success)
            kotlinx.coroutines.withTimeout(15_000) {
                while (repository.getSnapshots(id).none { it.metricKey == "Network" }) delay(200)
            }
            val address = (app.adbManager.executeShell("ip -4 -o addr show dev wlan0") as com.alipay.pi.service.adb.AdbResult.Success).output
                .let { Regex("inet ([0-9.]+)/").find(it)?.groupValues?.get(1) }
            requireNotNull(address)
            val ping = app.adbManager.executeShell("ping -I $address -c 1 -W 2 10.0.2.2")
            assertTrue(ping is com.alipay.pi.service.adb.AdbResult.Success && ping.output.contains("1 received"))
            kotlinx.coroutines.withTimeout(15_000) {
                while (repository.getSnapshots(id).none { sample -> sample.metricKey == "Network" && sample.processes.orEmpty().any {
                    it.name == "com.alipay.pi.test" && (it.wlanNamespaceRxKb ?: 0f) > 0f && (it.wlanNamespaceTxKb ?: 0f) > 0f
                } }) delay(200)
            }
            val current = dependencies.workflow().executeProtected("solopi://startaction/performance?action=current&mode=current")
            assertTrue(current.message, current.success)
            val processes = current.data.getAsJsonObject("structuredValues").getAsJsonObject("Network").getAsJsonArray("processes")
            assertTrue(current.data.toString(), processes.any { it.asJsonObject.get("name").asString == "com.alipay.pi.test" && it.asJsonObject.has("wlanNamespaceRxKb") })
            assertTrue(current.data.toString(), current.data.getAsJsonObject("values").entrySet().any {
                it.value.isJsonPrimitive && it.value.asString.contains("WLAN") && it.value.asString.contains("com.alipay.pi.test")
            })
            val reset = if (args.getString("disposableWlanReset") == "1") requireNotNull(repository.recordReset(id, "Network")) else null
            if (reset != null) {
                kotlinx.coroutines.withTimeout(20_000) {
                    while (repository.getSnapshots(id).none { sample -> (sample.sampleId ?: 0) > reset.afterSampleId &&
                            sample.appUidRxBytes != null && sample.processes.orEmpty().any { it.name == "com.alipay.pi.test" && it.wlanNamespaceRxKb != null } }) delay(200)
                }
                if (args.getString("disposableUidTraffic") == "1") {
                    val trafficPort = requireNotNull(args.getString("trafficPort")?.toIntOrNull()).also { require(it in 1..65535) }
                    val baseline = repository.getSnapshots(id).first { (it.sampleId ?: 0) > reset.afterSampleId && it.appUidRxBytes != null }
                    app.startActivity(android.content.Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.testing.NetworkTrafficFixtureActivity")
                        .putExtra("port", trafficPort).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    kotlinx.coroutines.withTimeout(20_000) {
                        while (repository.getSnapshots(id).none { (it.sampleId ?: 0) > (baseline.sampleId ?: 0) &&
                                (it.appUidRxBytes ?: 0L) - baseline.appUidRxBytes!! >= 4L * 1024 * 1024 }) delay(200)
                    }
                }
                val secondPing = app.adbManager.executeShell("ping -I $address -c 1 -W 2 10.0.2.2")
                assertTrue(secondPing is com.alipay.pi.service.adb.AdbResult.Success && secondPing.output.contains("1 received"))
                kotlinx.coroutines.withTimeout(15_000) {
                    while (repository.getSnapshots(id).count { (it.sampleId ?: 0) > reset.afterSampleId } < 2) delay(200)
                }
            }
            val stop = dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&sessionId=$id")
            assertTrue(stop.message, stop.success)
            val chartSeries = com.alipay.pi.ui.test.chart.wlanChartSeries(repository.getSnapshots(id))
            val target = chartSeries.single { it.name == "com.alipay.pi.test" }
            assertTrue(target.points.any { (it.rxKb ?: 0f) > 0f && (it.txKb ?: 0f) > 0f })
            assertTrue(target.points.any { it.rxKbS != null && it.txKbS != null })
            assertEquals(target.points.sortedBy { it.timestampMs }, target.points)
            val archive = ByteArrayOutputStream()
            assertTrue(repository.exportSessionCsvZip(id, archive))
            val names = mutableListOf<String>()
            val contents = mutableMapOf<String, String>()
            ZipInputStream(ByteArrayInputStream(archive.toByteArray())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    names.add(entry.name)
                    if (reset != null) contents[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                }
            }
            assertTrue(names.toString(), names.any { it.contains("-wlanNamespaceRx_Network_") })
            if (reset != null) {
                val saved = repository.getSnapshots(id).filter { (it.sampleId ?: 0) > reset.afterSampleId }
                val uidPost = saved.first { it.appUidRxBytes != null }
                val post = saved.first { sample ->
                    sample.processes.orEmpty().any { process -> process.name == "com.alipay.pi.test" && process.wlanNamespaceRxKb != null } }
                val process = post.processes.orEmpty().single { it.name == "com.alipay.pi.test" }
                val uidCsv = contents.entries.single { it.key.startsWith("resetAppUidRx_Network_") }.value
                assertTrue(uidCsv, uidCsv.lines().any { it.startsWith("${uidPost.appUidTrafficSampledAtMs ?: uidPost.timestampMs},0.0,") })
                if (args.getString("disposableUidTraffic") == "1") {
                    assertTrue(uidCsv, uidCsv.lines().drop(1).any { line ->
                        (line.split(',').getOrNull(1)?.toDoubleOrNull() ?: 0.0) >= 4.0 * 1024 * 1024
                    })
                }
                val processCsv = contents.entries.single { it.key.startsWith("pid${process.pid}p") && it.key.contains("-resetWlanNamespaceRx_Network_") }.value
                assertTrue(processCsv, processCsv.lines().any { it.startsWith("${process.wlanNamespaceSampledAtMs ?: post.timestampMs},0.0,") })
            }
        } finally {
            if (database.performanceSessionDao().getRunning()?.id == id)
                dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&sessionId=$id")
            repository.deleteSession(id)
            app.adbManager.disconnect()
        }
    }
    @Test
    fun displaySupportsLegacySamplingAndStops() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val dao = dependencies.database().performanceSessionDao()
        assertEquals(null, dao.getRunning())
        val id = "legacy-display-${UUID.randomUUID()}"
        val result = dependencies.workflow().executeProtected(
            "solopi://startaction/performance?action=start&mode=display&targetApp=${app.packageName}" +
                "&items=CPU%2CMemory&sampling_policy=legacy_per_metric&sessionId=$id"
        )
        assertTrue(result.message, result.success)
        try {
            delay(2_200)
            assertEquals("display", dao.getById(id)?.workflowMode)
            val samples = dependencies.database().performanceSampleDao().getBySession(id)
            assertTrue(samples.any { it.metricKey == "CPU" })
            assertTrue(samples.any { it.metricKey == "Memory" })
            val status = dependencies.workflow().executeProtected(
                "solopi://startaction/performance?action=status&mode=display"
            )
            assertTrue(status.message, status.success)
            assertEquals(id, status.data.getAsJsonObject("session").get("id").asString)
            val statusKeys = status.data.getAsJsonArray("samples").map { it.asJsonObject.get("metricKey").asString }.toSet()
            assertTrue(statusKeys.containsAll(setOf("CPU", "Memory")))
            val stop = dependencies.workflow().executeProtected(
                "solopi://startaction/performance?action=stop&mode=display&sessionId=$id"
            )
            assertTrue(stop.message, stop.success)
            assertEquals("completed", dao.getById(id)?.status)
        } finally {
            if (dao.getRunning()?.id == id) {
                dependencies.workflow().executeProtected(
                    "solopi://startaction/performance?action=stop&mode=display&sessionId=$id"
                )
            }
            dao.delete(id)
        }
    }

    @Test
    fun missingModeCannotStopDisplaySession() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val dao = dependencies.database().performanceSessionDao()
        assertEquals(null, dao.getRunning())
        val id = "display-guard-${UUID.randomUUID()}"
        dao.upsert(com.alipay.pi.data.db.PerformanceSessionEntity(
            id = id, name = "display guard", targetPackage = app.packageName,
            sampleIntervalMs = 1000, workflowMode = "display"
        ))
        try {
            val result = dependencies.workflow().executeProtected(
                "solopi://startaction/performance?action=stop&sessionId=$id"
            )
            assertTrue(result.message, !result.success)
            assertEquals("running", dao.getById(id)?.status)
        } finally {
            dao.delete(id)
        }
    }

    @Test
    fun legacySchemeStoresIndependentMetricSamplesAndStops() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val database = dependencies.database()
        val repository = PerformanceSessionRepository(
            database.performanceSessionDao(), database.performanceSampleDao(),
            database.performanceResponseEventDao(), Gson(), database.performanceResetEventDao()
        )
        val args = InstrumentationRegistry.getArguments()
        val preserve = args.getString("disposableRealChart") == "1"
        val fixtureId = if (preserve) requireNotNull(args.getString("fixtureId")).also { require(UUID.fromString(it).toString() == it) } else null
        val id = if (fixtureId == null) "legacy-scheme-${UUID.randomUUID()}" else "legacy-chart-$fixtureId"
        check(repository.getSession(id) == null)
        val localAdb = if (args.getString("disposableStatusAdb") == "1") {
            val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
            require(port in 1..65535)
            (app as com.alipay.pi.QwenPawApplication).adbManager.also { adb ->
                kotlinx.coroutines.withTimeout(15_000) {
                    while (!adb.isLocalConnected) { adb.connect("127.0.0.1", port); if (!adb.isLocalConnected) delay(250) }
                }
            }
        } else null
        var completed = false
        try {
            val start = dependencies.workflow().executeProtected(
                "solopi://startaction/performance?action=start&mode=normal&targetApp=${app.packageName}" +
                    "&items=CPU%2CMemory%2CStatus%2CNetwork%2CBattery%2CTemperature%2CFPS" +
                    "&sampling_policy=legacy_per_metric&intervalMs=1000&sessionId=$id"
            )
            assertTrue(start.message, start.success)
            delay(2_200)
            val expected = setOf("CPU", "Memory", "Status", "Network", "Battery", "Temperature", "FPS")
            var samples = repository.getSnapshots(id)
            if (localAdb != null) kotlinx.coroutines.withTimeout(30_000) {
                while (expected.any { metric -> samples.count { it.metricKey == metric } < 2 }) {
                    delay(250)
                    samples = repository.getSnapshots(id)
                }
            }
            val keys = samples.mapNotNull { it.metricKey }.toSet()
            assertTrue("Expected all metric samples, got: $keys", expected.all { it in keys })
            expected.forEach { metric -> assertTrue("$metric sample count", samples.count { it.metricKey == metric } >= 2) }
            assertTrue(samples.filter { it.metricKey == "CPU" }.zipWithNext().all { it.first.timestampMs <= it.second.timestampMs })
            val cpuSeries = com.alipay.pi.ui.test.chart.processChartSeries(samples, "CPU") { it.cpuPercent }
            val memorySeries = com.alipay.pi.ui.test.chart.processChartSeries(samples, "Memory") { it.pssMb }
            assertTrue("Recorded CPU must reach process chart", cpuSeries.any { it.points.any { p -> p.value != null } })
            assertTrue("Recorded PSS must reach process chart", memorySeries.any { it.points.any { p -> p.value != null } })
            val appCpu = com.alipay.pi.ui.test.chart.sessionChartPoints(samples, "CPU") { it.appCpuPercent }
            assertTrue("Recorded application CPU must reach chart", appCpu.any { it.value != null })
            if (localAdb != null) {
                val statusVm = com.alipay.pi.ui.test.chart.processChartSeries(samples, "Status") { it.vmSizeMb }
                val statusRss = com.alipay.pi.ui.test.chart.processChartSeries(samples, "Status") { it.vmRssMb }
                val statusThreads = com.alipay.pi.ui.test.chart.processChartSeries(samples, "Status") { it.threadCount?.toFloat() }
                assertTrue("VmSize must reach chart", statusVm.any { it.points.any { p -> p.value != null } })
                assertTrue("VmRSS must reach chart", statusRss.any { it.points.any { p -> p.value != null } })
                assertTrue("Thread count must reach chart", statusThreads.any { it.points.any { p -> p.value != null } })
            }
            val current = dependencies.workflow().executeProtected(
                "solopi://startaction/performance?action=current&mode=current"
            )
            assertTrue(current.message, current.success)
            val byMetric = current.data.getAsJsonObject("sampledAtByMetric")
            assertTrue(current.data.toString(), byMetric != null && expected.all { byMetric.has(it) })
            val stop = dependencies.workflow().executeProtected(
                "solopi://startaction/performance?action=stop&sessionId=$id"
            )
            assertTrue(stop.message, stop.success)
            assertEquals("completed", repository.getSession(id)?.status)
            val archive = ByteArrayOutputStream()
            assertTrue(repository.exportSessionCsvZip(id, archive))
            val entries = mutableMapOf<String, String>()
            ZipInputStream(ByteArrayInputStream(archive.toByteArray())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                }
            }
            assertTrue(entries.keys.any { it.contains("appCpu_CPU_") })
            assertTrue(entries.keys.any { it.contains("appPss_Memory_") })
            assertTrue(entries.keys.any { it.contains("deviceRxSpeed_Network_") })
            val exported = entries.getValue("session.json")
            assertTrue(exported.contains("\"metricKey\":\"CPU\""))
            assertTrue(exported.contains("\"metricKey\":\"Memory\""))
            completed = true
        } finally {
            if (database.performanceSessionDao().getRunning()?.id == id)
                dependencies.workflow().executeProtected("solopi://startaction/performance?action=stop&sessionId=$id")
            if (!preserve || !completed) repository.deleteSession(id)
            localAdb?.disconnect()
        }
    }
}
