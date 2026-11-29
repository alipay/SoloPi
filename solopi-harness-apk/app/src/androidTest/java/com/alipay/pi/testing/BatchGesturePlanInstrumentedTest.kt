package com.alipay.pi.testing

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatchGesturePlanInstrumentedTest {
    @Test fun explicitStopConfirmsReleaseAndDoesNotSendFurtherMoves() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val marker = markLog(adb)
            val probe = LiveActivityProbe.open(context, adb, "com.alipay.pi.test")
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            val samples = requireNotNull(LocalGestureSchedule.legacy(listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000)), 8_000, 1080, 1920))
            val stream = adb.openLocalHelperStream(BatchGesturePlanTransport.command(context.applicationInfo.sourceDir,
                "com.alipay.pi.test", java.util.UUID.randomUUID().toString().replace("-", "")))
            try {
                assertTrue(stream.source.readUtf8LineStrict(256).startsWith("READY "))
                stream.sink.writeUtf8("CHECK 1 $activity\nPLAN ${samples.size} 8000\n")
                samples.forEach { stream.sink.writeUtf8("P ${it.offsetMs} ${it.point.x} ${it.point.y}\n") }
                stream.sink.writeUtf8("END\n").flush()
                assertEquals("PLAN_OK", stream.source.readUtf8LineStrict(256))
                suspend fun log(): String = logSince(adb, marker)
                withTimeout(5_000) { while (!log().contains("action=0 x=300 y=800")) delay(25) }
                stream.sink.writeUtf8("STOP\n").flush()
                val reply = stream.source.readUtf8LineStrict(256)
                assertTrue("Release was not confirmed: $reply", reply.startsWith("ERROR released "))
                val output = withTimeout(5_000) {
                    while (true) {
                        val current = log()
                        if (current.contains("action=3 ")) return@withTimeout current
                        delay(25)
                    }
                    @Suppress("UNREACHABLE_CODE") ""
                }
                val afterCancel = output.substringAfterLast("action=3 ")
                assertFalse("Move sent after cancellation: $afterCancel", afterCancel.contains("action=2 "))
            } finally { stream.close() }
        } finally { adb.disconnect() }
    }

    @Test fun incompletePlanExpiresAndReleasesTheLock() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val probe = LiveActivityProbe.open(context, adb, "com.alipay.pi.test")
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            suspend fun open() = adb.openLocalHelperStream(BatchGesturePlanTransport.command(context.applicationInfo.sourceDir,
                "com.alipay.pi.test", java.util.UUID.randomUUID().toString().replace("-", "")))
            val first = open()
            try {
                assertTrue(first.source.readUtf8LineStrict(256).startsWith("READY "))
                first.sink.writeUtf8("CHECK 1 $activity\nPLAN 3 50\nP 0 300 800\n").flush()
                val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
                val reply = try { pool.submit<String?> { runCatching { first.source.readUtf8LineStrict(256) }.getOrNull() }
                    .get(8, java.util.concurrent.TimeUnit.SECONDS) } finally { pool.shutdownNow() }
                assertNull("An incomplete plan must terminate", reply)
            } finally { first.close() }
            val next = open()
            try { assertTrue("Lock not released", next.source.readUtf8LineStrict(256).startsWith("READY ")) }
            finally { next.close() }
        } finally { adb.disconnect() }
    }

    @Test fun measureBatchPlanOnFixture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val probe = LiveActivityProbe.open(context, adb, "com.alipay.pi.test")
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            val samples = requireNotNull(LocalGestureSchedule.legacy(listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000)), 50, 1080, 1920))
            val measurements = mutableListOf<String>()
            repeat(5) {
                val marker = markLog(adb)
                val stream = adb.openLocalHelperStream(BatchGesturePlanTransport.command(context.applicationInfo.sourceDir,
                    "com.alipay.pi.test", java.util.UUID.randomUUID().toString().replace("-", "")))
                try {
                    assertTrue(stream.source.readUtf8LineStrict(256).startsWith("READY "))
                    stream.sink.writeUtf8("CHECK 1 $activity\nPLAN ${samples.size} 50\n")
                    samples.forEach { stream.sink.writeUtf8("P ${it.offsetMs} ${it.point.x} ${it.point.y}\n") }
                    stream.sink.writeUtf8("END\n").flush()
                    assertEquals("PLAN_OK", stream.source.readUtf8LineStrict(256))
                    val result = stream.source.readUtf8LineStrict(256)
                    delay(100)
                    val output = logSince(adb, marker)
                    val turn = Regex("action=(?:2|history) x=500 y=800 elapsed=(\\d+)").findAll(output).lastOrNull()?.groupValues?.get(1)
                    val up = Regex("action=1 x=500 y=1000 elapsed=(\\d+)").findAll(output).lastOrNull()?.groupValues?.get(1)
                    val cancel = Regex("action=3 .*?elapsed=(\\d+)").findAll(output).lastOrNull()?.groupValues?.get(1)
                    println("PLAN_MEASUREMENT result=$result turn=$turn up=$up cancel=$cancel")
                    measurements.add("$result/$turn/$up/$cancel")
                    assertTrue("Unexpected helper response: $result", result == "DONE" || result.startsWith("ERROR "))
                    assertTrue("Missing release: $output", up != null || cancel != null)
                    if (result == "DONE") {
                        assertTrue("Missing or late waypoint: $output", turn != null && turn.toLong() <= 50)
                        assertTrue("Missing or late release: $output", up != null && up.toLong() <= 75)
                    }
                } finally { stream.close() }
            }
            println("PLAN_SUMMARY ${measurements.joinToString(";")}")
        } finally { adb.disconnect() }
    }

    @Test fun disconnectStopsScheduledMultiTapAndReleasesLock() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val marker = markLog(adb)
            val probe = LiveActivityProbe.open(context, adb, "com.alipay.pi.test")
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            val stream = adb.openLocalHelperStream(BatchGesturePlanTransport.command(context.applicationInfo.sourceDir,
                "com.alipay.pi.test", java.util.UUID.randomUUID().toString().replace("-", "")))
            try {
                assertTrue(stream.source.readUtf8LineStrict(256).startsWith("READY "))
                stream.sink.writeUtf8("CHECK 1 $activity\nTAPS 10 2000 300 800\n").flush()
                assertEquals("PLAN_OK", stream.source.readUtf8LineStrict(256))
                withTimeout(5_000) { while (!logSince(adb, marker).contains("action=1 x=300 y=800")) delay(25) }
                val before = logSince(adb, marker)
                val beforeCount = Regex("action=0 x=300 y=800").findAll(before).count()
                assertTrue("No click before disconnect: $before", beforeCount >= 1)
                stream.close()
                delay(2_200)
                val output = logSince(adb, marker)
                assertEquals("Unexpected clicks after disconnect: $output", beforeCount, Regex("action=0 x=300 y=800").findAll(output).count())
                val next = LocalBatchGestureReplay(context, adb).executeTaps(300, 800, 1, 100)
                assertTrue("Input lock not released: $next", next.completed && next.releaseConfirmed)
            } finally { stream.close() }
        } finally { adb.disconnect() }
    }

    @Test fun disconnectCancelsTheBatchPointer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val marker = markLog(adb)
            val probe = LiveActivityProbe.open(context, adb, "com.alipay.pi.test")
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            val samples = requireNotNull(LocalGestureSchedule.legacy(listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000)), 8_000, 1080, 1920))
            val stream = adb.openLocalHelperStream(BatchGesturePlanTransport.command(context.applicationInfo.sourceDir,
                "com.alipay.pi.test", java.util.UUID.randomUUID().toString().replace("-", "")))
            try {
                assertTrue(stream.source.readUtf8LineStrict(256).startsWith("READY "))
                stream.sink.writeUtf8("CHECK 1 $activity\nPLAN ${samples.size} 8000\n")
                samples.forEach { stream.sink.writeUtf8("P ${it.offsetMs} ${it.point.x} ${it.point.y}\n") }
                stream.sink.writeUtf8("END\n").flush()
                assertEquals("PLAN_OK", stream.source.readUtf8LineStrict(256))
                suspend fun log(): String = logSince(adb, marker)
                withTimeout(5_000) { while (!log().contains("action=0 x=300 y=800")) delay(25) }
                stream.close()
                withTimeout(5_000) { while (!log().contains("action=3 ")) delay(25) }
            } finally { stream.close() }
        } finally { adb.disconnect() }
    }

    @Test fun foregroundChangeCancelsTheBatchPointer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val marker = markLog(adb)
            val probe = LiveActivityProbe.open(context, adb, "com.alipay.pi.test")
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            val samples = requireNotNull(LocalGestureSchedule.legacy(listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000)), 8_000, 1080, 1920))
            val stream = adb.openLocalHelperStream(BatchGesturePlanTransport.command(context.applicationInfo.sourceDir,
                "com.alipay.pi.test", java.util.UUID.randomUUID().toString().replace("-", "")))
            try {
                assertTrue(stream.source.readUtf8LineStrict(256).startsWith("READY "))
                stream.sink.writeUtf8("CHECK 1 $activity\nPLAN ${samples.size} 8000\n")
                samples.forEach { stream.sink.writeUtf8("P ${it.offsetMs} ${it.point.x} ${it.point.y}\n") }
                stream.sink.writeUtf8("END\n").flush()
                assertEquals("PLAN_OK", stream.source.readUtf8LineStrict(256))
                suspend fun log(): String = logSince(adb, marker)
                withTimeout(5_000) { while (!log().contains("action=0 x=300 y=800")) delay(25) }
                context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
                val reply = try { pool.submit<String> { stream.source.readUtf8LineStrict(256) }.get(5, java.util.concurrent.TimeUnit.SECONDS) }
                    finally { pool.shutdownNow() }
                assertTrue("Activity change should fail: $reply", reply.startsWith("ERROR "))
                withTimeout(5_000) { while (!log().contains("action=3 ")) delay(25) }
            } finally { stream.close() }
        } finally { adb.disconnect() }
    }
    private suspend fun markLog(adb: AdbManager): String {
        val marker = "BATCH_" + java.util.UUID.randomUUID().toString().replace("-", "")
        check(adb.executeShell("log -t SoloPiSyntheticGestureTiming $marker") is com.alipay.pi.service.adb.AdbResult.Success)
        return marker
    }

    private suspend fun logSince(adb: AdbManager, marker: String): String =
        (adb.executeShell("logcat -d -s SoloPiSyntheticGestureTiming:I '*:S'") as com.alipay.pi.service.adb.AdbResult.Success)
            .output.substringAfter(marker, "")
}
