package com.alipay.pi.testing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.app.ActivityManager
import android.provider.Settings
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.deviceUsedMemoryMb
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in probe of a disposable device with an already running test fixture and local ADB. */
@RunWith(AndroidJUnit4::class)
class PerformanceHardwareInstrumentedTest {
    @Test fun wlanNamespaceCountersFollowTargetProcesses() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("localAdbPort")?.toIntOrNull()
        assumeTrue("Isolated emulator and local ADB bridge required", args.getString("disposableWlanFixture") == "1" && port != null && port in 1..65535)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.testing.PerformanceFrameFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(700)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.testing.PerformanceWorkerFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(700)
            val collector = PerformanceCollector(context, adb)
            collector.newSession().use { session ->
                session.sample("com.alipay.pi.test", items = setOf("Network"))
                val wlanAddress = (adb.executeShell("ip -4 -o addr show dev wlan0") as AdbResult.Success).output
                    .let { Regex("inet ([0-9.]+)/").find(it)?.groupValues?.get(1) }
                requireNotNull(wlanAddress)
                val ping = adb.executeShell("ping -I $wlanAddress -c 1 -W 2 10.0.2.2")
                assertTrue("Isolated emulator WLAN traffic must succeed", ping is AdbResult.Success && ping.output.contains("1 received"))
                delay(1000)
                val sample = session.sample("com.alipay.pi.test", items = setOf("Network"))
                val processes = requireNotNull(sample.processes)
                val main = processes.single { it.name == "com.alipay.pi.test" }
                val worker = processes.single { it.name == "com.alipay.pi.test:performance_worker" }
                assertNotNull("Main WLAN namespace must be readable", main.wlanNamespaceRxKb)
                assertNotNull("Worker WLAN namespace must be readable", worker.wlanNamespaceRxKb)
                assertNotNull(main.wlanNamespaceRxKbS)
                assertNotNull(worker.wlanNamespaceSampledAtMs)
                assertTrue("WLAN receive must increase after traffic", main.wlanNamespaceRxKb!! > 0f && worker.wlanNamespaceRxKb!! > 0f)
                assertTrue("WLAN transmit must increase after traffic", main.wlanNamespaceTxKb!! > 0f && worker.wlanNamespaceTxKb!! > 0f)
                assertTrue(processes.all { it.name == "com.alipay.pi.test" || it.name.startsWith("com.alipay.pi.test:") })
                adb.disconnect()
                val disconnected = session.sample("com.alipay.pi.test", items = setOf("Network"))
                assertTrue(disconnected.processes.orEmpty().all { it.wlanNamespaceRxKb == null })
                adb.connect("127.0.0.1", port!!)
                assertTrue(adb.isLocalConnected)
                val baseline = session.sample("com.alipay.pi.test", items = setOf("Network"))
                assertTrue(baseline.processes.orEmpty().all { it.wlanNamespaceRxKb == null })
                delay(500)
                val resumed = session.sample("com.alipay.pi.test", items = setOf("Network"))
                assertNotNull(resumed.processes?.single { it.name == "com.alipay.pi.test" }?.wlanNamespaceRxKb)
            }
        } finally { adb.disconnect() }
    }
    @Test fun waitedChildCpuMatchesRealProcCounters() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Explicit isolated emulator required", InstrumentationRegistry.getArguments().getString("disposableChildCpu") == "1")
        val command = "grep \"^cpu \" /proc/stat; cat /proc/\u0024\u0024/stat; " +
            "(i=0; while [ \u0024i -lt 100000 ]; do i=\u0024((i+1)); done) & wait; " +
            "grep \"^cpu \" /proc/stat; cat /proc/\u0024\u0024/stat\n"
        val descriptors = instrumentation.uiAutomation.executeShellCommandRw("sh")
        java.io.FileOutputStream(descriptors[1].fileDescriptor).bufferedWriter().use { it.write(command) }
        descriptors[1].close()
        val output = descriptors[0].use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText() }
        val lines = output.lineSequence().filter { it.isNotBlank() }.toList()
        assertEquals(output, 4, lines.size)
        val before = requireNotNull(PerformanceCollector.parseCpuProcSnapshot(lines.take(2).joinToString("\n")))
        val after = requireNotNull(PerformanceCollector.parseCpuProcSnapshot(lines.drop(2).joinToString("\n")))
        assertEquals(before.startTicks, after.startTicks)
        val childDelta = requireNotNull(after.childTicks) - requireNotNull(before.childTicks)
        assertTrue("Waited child must consume measurable CPU", childDelta > 0)
        val state = PerformanceCollector.SamplingState()
        state.cpu(123, before)
        state.cpu(123, after)
        val expected = (100.0 * ((after.processTicks - before.processTicks).toDouble() + childDelta) /
            (after.totalTicks - before.totalTicks)).toFloat()
        assertEquals(expected, requireNotNull(state.cpuShareWithChildren(123)), 0.001f)
        assertTrue(requireNotNull(state.cpuShareWithChildren(123)) > requireNotNull(state.cpuDeviceShare(123)))
    }

    @Test fun globalSessionTrafficCsvMatchesRealNetworkSamples() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Isolated emulator and local traffic server required", args.getString("disposableGlobalTraffic") == "1")
        val trafficPort = requireNotNull(args.getString("trafficPort")?.toIntOrNull()).also { require(it in 1024..65535) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            PerformanceCollector(context, adb).newSession().use { collector ->
                val before = collector.sample(context.packageName, items = setOf("Network"))
                val received = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    java.net.Socket("10.0.2.2", trafficPort).use { socket ->
                        socket.soTimeout = 10_000
                        val buffer = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) { val n = socket.getInputStream().read(buffer); if (n < 0) break; total += n }
                        total
                    }
                }
                assertEquals(2L * 1024 * 1024, received)
                delay(500)
                val after = collector.sample(context.packageName, items = setOf("Network"))
                val baseline = requireNotNull(before.deviceRxBytes)
                val finalRx = requireNotNull(after.deviceRxBytes)
                assertTrue("Device RX delta should include the test transfer", finalRx - baseline >= received)
                val session = com.alipay.pi.data.db.PerformanceSessionEntity(id = "network", name = "network", targetPackage = context.packageName,
                    status = com.alipay.pi.data.db.PerformanceSessionStatus.COMPLETED,
                    sampleIntervalMs = 1000, startedAt = before.timestampMs, endedAt = after.timestampMs)
                val database = androidx.room.Room.inMemoryDatabaseBuilder(context, com.alipay.pi.data.db.AppDatabase::class.java).build()
                val exports = try {
                    val repository = com.alipay.pi.data.repository.PerformanceSessionRepository(database.performanceSessionDao(),
                        database.performanceSampleDao(), database.performanceResponseEventDao(), com.google.gson.Gson(), database.performanceResetEventDao())
                    repository.createSession(session)
                    repository.appendSnapshot(session.id, before)
                    repository.appendSnapshot(session.id, after)
                    val normal = java.io.ByteArrayOutputStream()
                    assertTrue(repository.exportSessionCsvZip(session.id, normal))
                    val history = java.io.ByteArrayOutputStream()
                    assertEquals(com.alipay.pi.data.repository.HistoryArchiveResult.EXPORTED,
                        repository.exportHistoryCsvZip(session.id, history, 10))
                    listOf(normal.toByteArray(), history.toByteArray())
                } finally { database.close() }
                for (bytes in exports) {
                    val entries = mutableMapOf<String, String>()
                    java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zip ->
                        while (true) { val entry = zip.nextEntry ?: break; entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8) }
                    }
                    val lines = entries.getValue("sessionDeviceRx_Network_${before.timestampMs}_${after.timestampMs}.csv").lines()
                    assertEquals(0.0, lines[1].split(',')[1].toDouble(), 0.0)
                    assertEquals((finalRx - baseline) / 1024.0, lines[2].split(',')[1].toDouble(), 0.0)
                    val txBefore = requireNotNull(before.deviceTxBytes)
                    val txAfter = requireNotNull(after.deviceTxBytes)
                    assertTrue("Device TX counter should not move backwards", txAfter >= txBefore)
                    val txLines = entries.getValue("sessionDeviceTx_Network_${before.timestampMs}_${after.timestampMs}.csv").lines()
                    assertEquals(0.0, txLines[1].split(',')[1].toDouble(), 0.0)
                    assertEquals((txAfter - txBefore) / 1024.0, txLines[2].split(',')[1].toDouble(), 0.0)
                    val status = com.google.gson.JsonParser.parseString(entries.getValue("network-counter-status.json")).asJsonObject
                    assertTrue(!status.getAsJsonObject("rx").get("counterReset").asBoolean)
                }
            }
        } finally { adb.disconnect() }
    }
    @Test fun nonDebuggableThirdPartyCpuAndMemoryAreSampled() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit isolated fixture required", args.getString("disposableThirdPartyPerformance") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val target = "com.solopi.trafficfixture"
        val info = context.packageManager.getApplicationInfo(target, 0)
        assertEquals(0, info.flags and ApplicationInfo.FLAG_DEBUGGABLE)
        assertTrue(info.uid >= 10_000)
        val adb = AdbManager(context)
        try {
            context.startActivity(Intent().setClassName(target, "com.alipay.pi.testing.NetworkTrafficFixtureActivity")
                .putExtra("performanceLoad", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            val pidOutput = (adb.executeShell("pidof $target") as AdbResult.Success).output
            val pid = requireNotNull(pidOutput.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull())
            PerformanceCollector(context, adb).newSession().use { session ->
                session.sample(target, items = setOf("CPU", "Memory", "Status"))
                delay(1_100)
                val sample = session.sample(target, items = setOf("CPU", "Memory", "Status"))
                val systemMemory = ActivityManager.MemoryInfo().also {
                    (context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
                }
                val used = requireNotNull(PerformanceSnapshot(timestampMs = sample.timestampMs,
                    totalMemMb = sample.totalMemMb, availMemMb = sample.availMemMb).deviceUsedMemoryMb())
                val systemUsed = systemMemory.totalMem / 1_048_576 - systemMemory.availMem / 1_048_576
                assertTrue("Device used memory must agree with system memory information", used > 0 && kotlin.math.abs(used - systemUsed) < 128)
                assertEquals("adb", sample.collectionMethod)
                assertTrue("Third-party CPU load must be visible", (sample.appCpuPercent ?: 0f) > 0f)
                assertTrue("Third-party PSS must be available", (sample.appPssMb ?: 0f) > 0f)
                assertTrue("Third-party thread count must be available", (sample.processThreadCount ?: 0) > 0)
                assertTrue("Selected process must match shell PID", sample.processes.orEmpty().any { it.pid == pid && it.name == target })
                val raw = (adb.executeShell("dumpsys meminfo $pid") as AdbResult.Success).output
                val independentPss = requireNotNull(PerformanceCollector.parseMemorySnapshot(raw)).first
                assertTrue("PSS must agree with an independent shell sample", sample.appPssMb!! / independentPss in 0.5f..2f)
                val privateDirtyKb = requireNotNull(
                    Regex("(?m)^\\s*TOTAL\\s+\\d+\\s+(\\d+)\\s+").find(raw)?.groupValues?.get(1)?.toLongOrNull()
                )
                val privateDirty = requireNotNull(sample.appPrivateDirtyMb)
                assertTrue("Third-party private dirty must be positive", privateDirty > 0f && privateDirtyKb > 0)
                assertTrue("Private dirty must agree with the system memory table", privateDirty / (privateDirtyKb / 1024f) in 0.5f..2f)
                assertEquals(privateDirty, requireNotNull(sample.processes.orEmpty().single { it.pid == pid }.privateDirtyMb), 0.001f)
                val database = androidx.room.Room.inMemoryDatabaseBuilder(context, com.alipay.pi.data.db.AppDatabase::class.java).build()
                try {
                    val repository = com.alipay.pi.data.repository.PerformanceSessionRepository(database.performanceSessionDao(),
                        database.performanceSampleDao(), database.performanceResponseEventDao(), com.google.gson.Gson(), database.performanceResetEventDao())
                    val record = com.alipay.pi.data.db.PerformanceSessionEntity(id = "actual-memory", name = "memory", targetPackage = target,
                        status = com.alipay.pi.data.db.PerformanceSessionStatus.COMPLETED, sampleIntervalMs = 1000,
                        startedAt = sample.timestampMs - 100, endedAt = sample.timestampMs + 100)
                    repository.createSession(record)
                    repository.appendSnapshot(record.id, sample, "Memory")
                    assertEquals(used, repository.getSnapshots(record.id).single().deviceUsedMemoryMb())
                    val normal = java.io.ByteArrayOutputStream()
                    assertTrue(repository.exportSessionCsvZip(record.id, normal))
                    val history = java.io.ByteArrayOutputStream()
                    assertEquals(com.alipay.pi.data.repository.HistoryArchiveResult.EXPORTED,
                        repository.exportHistoryCsvZip(record.id, history, 10))
                    for (bytes in listOf(normal.toByteArray(), history.toByteArray())) {
                        var actual: Long? = null
                        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zip ->
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                if (entry.name.startsWith("deviceUsedMemory_Memory_"))
                                    actual = zip.readBytes().toString(Charsets.UTF_8).lines()[1].split(',')[1].toLong()
                            }
                        }
                        assertEquals(used, actual)
                    }
                } finally { database.close() }
            }
        } finally { adb.disconnect() }
    }

    @Test fun nonDebuggableThirdPartyTrafficProducesUidRate() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit isolated fixture required", args.getString("disposableThirdPartyTraffic") == "1")
        val adbPort = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val trafficPort = requireNotNull(args.getString("trafficPort")?.toIntOrNull()).also { require(it in 1..65535) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val target = "com.solopi.trafficfixture"
        val info = context.packageManager.getApplicationInfo(target, 0)
        assertEquals(0, info.flags and ApplicationInfo.FLAG_DEBUGGABLE)
        assertTrue("Fixture must have an ordinary application UID", info.uid >= 10_000)
        assertTrue("This test requires usage access to be denied", !AppUidNetworkStats.hasUsageAccess(context))
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", adbPort)
            assertTrue(adb.isLocalConnected)
            assertTrue(adb.executeShell("logcat -c") is AdbResult.Success)
            suspend fun download(expectedCount: Int) {
                context.startActivity(Intent().setClassName(target, "com.alipay.pi.testing.NetworkTrafficFixtureActivity")
                    .putExtra("port", trafficPort).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                kotlinx.coroutines.withTimeout(10_000) {
                    while (true) {
                        val result = adb.executeShell("logcat -d -s NetworkTrafficFixture:I '*:S'") as? AdbResult.Success
                        if ((result?.output?.lineSequence()?.count { it.contains("RECEIVED 4194304") } ?: 0) >= expectedCount) break
                        delay(100)
                    }
                }
            }
            download(1)
            PerformanceCollector(context, adb).newSession().use { session ->
                val baseline = session.sample(target, items = setOf("Network"))
                assertEquals("adb_uid_stats", baseline.appUidTrafficSource)
                download(2); delay(1_100)
                val sample = session.sample(target, items = setOf("Network"))
                assertEquals("adb_uid_stats", sample.appUidTrafficSource)
                assertTrue("Third-party UID must include the received payload", (sample.appUidRxBytes ?: 0L) >= 4L * 1024 * 1024)
                assertTrue("Third-party receive rate must be positive", (sample.appUidRxSpeedKbS ?: 0f) > 0f)
            }
        } finally { adb.disconnect() }
    }

    @Test fun unsupportedSystemUidTableDoesNotInventTraffic() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableSystemTraffic") == "1" && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S)
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uid = context.packageManager.getApplicationInfo("com.android.shell", 0).uid
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            AppUidShellStatsReader(adb).use { assertNull("Missing system table must be unavailable", it.read(uid)) }
            PerformanceCollector(context, adb).newSession().use { session ->
                val sample = session.sample("com.android.shell", items = setOf("Network"))
                assertTrue("Unsupported table must not be labeled as ADB UID counters", sample.appUidTrafficSource != "adb_uid_stats")
            }
        } finally { adb.disconnect() }
    }

    @Test fun nonDebuggableUidTrafficUsesLocalSystemCounters() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Isolated emulator and local traffic server required", args.getString("disposableSystemTraffic") == "1")
        assumeTrue("System UID table is only probed on Android 12+", android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val trafficPort = requireNotNull(args.getString("trafficPort")?.toIntOrNull()).also { require(it in 1..65535) }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val target = "com.android.shell"
        val info = context.packageManager.getApplicationInfo(target, 0)
        assertEquals(0, info.flags and ApplicationInfo.FLAG_DEBUGGABLE)
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            suspend fun download() {
                val command = "printf 'GET / HTTP/1.0\\r\\n\\r\\n' | nc -w 5 10.0.2.2 $trafficPort >/dev/null"
                assertTrue(adb.executeShell(command) is AdbResult.Success)
            }
            download()
            AppUidShellStatsReader(adb).use { reader ->
                assertNotNull("Expected selected UID in system counter table", reader.read(info.uid))
                assertNull("Unknown UID must not return another row", reader.read(Int.MAX_VALUE))
            }
            PerformanceCollector(context, adb).newSession().use { session ->
                val baseline = session.sample(target, items = setOf("Network"))
                assertEquals("adb_uid_stats", baseline.appUidTrafficSource)
                download(); delay(1_100)
                val sample = session.sample(target, items = setOf("Network"))
                assertEquals("adb_uid_stats", sample.appUidTrafficSource)
                assertTrue("download must appear in selected UID counters", (sample.appUidRxBytes ?: 0L) >= 4 * 1024 * 1024)
                assertTrue("real-time receive rate must be positive", (sample.appUidRxSpeedKbS ?: 0f) > 0f)
            }
        } finally { adb.disconnect() }
    }

    @Test fun samplesNonDebuggableSystemAppCpuAndMemory() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Isolated emulator is required", args.getString("disposableSystemPerformance") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val target = "com.android.settings"
        val flags = context.packageManager.getApplicationInfo(target, 0).flags
        assertEquals("Fixture must not be debuggable", 0, flags and ApplicationInfo.FLAG_DEBUGGABLE)
        val adb = AdbManager(context)
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(1_000)
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            val pidOutput = (adb.executeShell("pidof com.android.settings") as AdbResult.Success).output
            val pid = requireNotNull(pidOutput.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull())
            assertTrue(pid > 0)
            PerformanceCollector(context, adb).newSession().use { session ->
                val snapshots = mutableListOf<PerformanceCollector.Snapshot>()
                repeat(3) {
                    snapshots += session.sample(target, items = setOf("CPU", "Memory", "Status"))
                    assertTrue(adb.executeShell("input swipe 400 1000 400 500 300") is AdbResult.Success)
                    delay(500)
                }
                assertTrue("Target CPU must reflect settings interaction", snapshots.any { (it.appCpuPercent ?: 0f) > 0f })
                val sample = snapshots.last()
                assertEquals("adb", sample.collectionMethod)
                assertTrue("Target PSS must be available", (sample.appPssMb ?: 0f) > 0f)
                assertTrue("Target process must match shell PID", sample.processes.orEmpty().any { it.pid == pid && it.name == target })
                assertTrue("Target thread count must be available", (sample.processThreadCount ?: 0) > 0)
                val raw = (adb.executeShell("dumpsys meminfo $pid") as AdbResult.Success).output
                val independent = requireNotNull(PerformanceCollector.parseMemorySnapshot(raw)).first
                assertTrue("PSS must be consistent with an independent shell reading", sample.appPssMb!! / independent in 0.5f..2f)
            }
        } finally { adb.disconnect() }
    }

    @Test fun brokenLocalAdbFallsBackWithinSamplingSession() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Abrupt-disconnect fixture must be explicitly enabled", args.getString("disposableAdbBreak") == "1")
        val port = args.getString("localAdbPort")?.toIntOrNull()
        assumeTrue("Disposable-device ADB bridge must be supplied", port != null && port in 1..65535)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val marker = java.io.File(context.filesDir, "solopi-test-adb-bridge-broken")
        check(!marker.exists())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isLocalConnected)
            PerformanceCollector(context, adb).newSession().use { session ->
                val pid = android.os.Process.myPid()
                session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                delay(1_100)
                assertEquals("adb", session.sample(context.packageName, pid, setOf("CPU", "Memory")).collectionMethod)
                instrumentation.sendStatus(1, android.os.Bundle().apply { putString("adbBreak", "READY") })
                kotlinx.coroutines.withTimeout(20_000) { while (!marker.isFile) delay(100) }
                kotlinx.coroutines.withTimeout(20_000) {
                    session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                    delay(1_100)
                    val fallback = session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                    assertTrue("Broken local connection must be marked disconnected", !adb.isLocalConnected)
                    assertEquals("android_api", fallback.collectionMethod)
                    assertNotNull(fallback.appCpuPercent)
                    assertTrue((fallback.appPssMb ?: 0f) > 0f)
                }
            }
        } finally { marker.delete(); adb.disconnect() }
    }

    @Test fun localAdbDisconnectAndReconnectSwitchesSamplingSource() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull()
        assumeTrue("Disposable-device ADB bridge must be supplied", port != null && port in 1..65535)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        val pid = android.os.Process.myPid()
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isLocalConnected)
            PerformanceCollector(context, adb).newSession().use { session ->
                session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                delay(1_100)
                val local = session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                assertEquals("adb", local.collectionMethod)
                assertNotNull(local.appCpuPercent)
                assertTrue((local.appPssMb ?: 0f) > 0f)

                adb.disconnect()
                assertTrue(!adb.isLocalConnected)
                session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                delay(1_100)
                val fallback = session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                assertEquals("android_api", fallback.collectionMethod)
                assertNotNull(fallback.appCpuPercent)
                assertTrue((fallback.appPssMb ?: 0f) > 0f)

                adb.connect("127.0.0.1", port)
                assertTrue(adb.isLocalConnected)
                session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                delay(1_100)
                val reconnected = session.sample(context.packageName, pid, setOf("CPU", "Memory"))
                assertEquals("adb", reconnected.collectionMethod)
                assertNotNull(reconnected.appCpuPercent)
                assertTrue((reconnected.appPssMb ?: 0f) > 0f)
            }
        } finally { adb.disconnect() }
    }

    @Test fun windowFramesFollowTheActualForegroundActivity() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull()
        assumeTrue("Disposable-device ADB bridge must be supplied", port != null && port in 1..65535)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        fun launch(name: String) = context.startActivity(Intent().setClassName("com.alipay.pi.test", name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue(adb.isLocalConnected)
            val collector = PerformanceCollector(context, adb)
            launch("com.alipay.pi.testing.PerformanceFrameFixtureActivity")
            delay(2_000)
            val foreground = collector.newSession().use { it.sample("com.alipay.pi.test", items = setOf("FPS")) }
            assertNotNull("Foreground fixture must produce window FPS", foreground.fps)
            assertNotNull("Foreground fixture must produce the legacy-style FPS estimate", foreground.legacyFpsEstimate)
            assertEquals("com.alipay.pi.test/com.alipay.pi.testing.PerformanceFrameFixtureActivity", foreground.frameActivity)
            assertNotNull(foreground.legacyJankyFrames)
            assertNotNull(foreground.legacyMaxFrameMs)
            assertNotNull(foreground.legacyJankPercent)
            val output = (adb.executeShell("dumpsys gfxinfo com.alipay.pi.test framestats") as AdbResult.Success).output
            assertNotNull("Fixture must have recent frames before switching", PerformanceCollector.parseFrameWindow(output, 60f, System.nanoTime()))
            launch("com.alipay.pi.testing.PerformanceWorkerFixtureActivity")
            delay(300)
            val current = (adb.executeShell("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'") as AdbResult.Success).output
            assertEquals("com.alipay.pi.test/com.alipay.pi.testing.PerformanceWorkerFixtureActivity",
                PerformanceCollector.parseForegroundActivity(current))
            val switched = collector.newSession().use { it.sample("com.alipay.pi.test", items = setOf("FPS")) }
            assertNull("A different Activity's frames must not be attributed to the foreground", switched.fps)
            assertNull(switched.frameSampledAtMs)
            assertNull(switched.frameActivity)
            assertNull(switched.legacyFpsEstimate)
        } finally { adb.disconnect() }
    }

    @Test fun samplesTwoRealFixtureProcessesDuringCpuLoad() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull()
        assumeTrue("Disposable-device ADB bridge must be supplied", port != null && port in 1..65535)
        val adb = AdbManager(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            adb.connect("127.0.0.1", port!!)
            assertTrue("Local fixture ADB must be connected", adb.isConnected)
            val cores = adb.openLocalHelperStream("grep -c '^cpu[0-9]' /proc/stat").use { it.source.readUtf8().trim().toInt() }
            assertTrue(cores > 0)
            val collector = PerformanceCollector(InstrumentationRegistry.getInstrumentation().targetContext, adb)
            collector.newSession().use { session ->
                val snapshots = mutableListOf<PerformanceCollector.Snapshot>()
                repeat(4) {
                    snapshots += session.sample("com.alipay.pi.test", items = setOf("CPU", "Memory", "Status"))
                    delay(1_000)
                }
                val worker = snapshots.flatMap { it.processes.orEmpty() }.filter { it.name == "com.alipay.pi.test:performance_worker" }
                val main = snapshots.flatMap { it.processes.orEmpty() }.filter { it.name == "com.alipay.pi.test" }
                assertTrue("Main fixture process must have memory and thread samples", main.any { (it.pssMb ?: 0f) > 0f && (it.threadCount ?: 0) > 0 })
                assertTrue("Busy fixture process must have memory, thread and CPU samples", worker.any {
                    (it.pssMb ?: 0f) > 0f && (it.threadCount ?: 0) > 0 && (it.cpuPercent ?: 0f) > 10f
                })
                assertTrue("Busy process must expose both CPU normalizations", worker.any {
                    val perCore = it.cpuPercent
                    val share = it.cpuDeviceSharePercent
                    perCore != null && perCore > 10f && share != null && kotlin.math.abs(perCore - share * cores) < 0.1f
                })
            }
        } finally { adb.disconnect() }
    }
}
