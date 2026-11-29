package com.alipay.pi.testing

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.UiClickMatcher
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimedGestureInstrumentedTest {
    @Test fun legacyShortWaypointCannotSucceedWhenLate() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000); clearLogs(automation)
            val points = listOf(
                com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint(300, 800),
                com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint(500, 800),
                com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint(500, 1000)
            )
            val result = LocalGestureReplay(context, adb).execute(points, 50, equalSegmentTime = true)
            delay(200)
            val output = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I '*:S'").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
            }
            val waypoint = Regex("action=(?:2|history) x=500 y=800 elapsed=(\\d+)").findAll(output).lastOrNull()
                ?.groupValues?.get(1)?.toLongOrNull()
            assertTrue("Waypoint missing: $output", waypoint != null)
            if (waypoint!! > 50) assertFalse("Late waypoint reported success", result.completed)
            if (result.completed) assertTrue("Successful gesture must end with UP", output.contains("action=1 x=500 y=1000 "))
            else assertTrue("Failed gesture must release or cancel", output.contains("action=3 ") || output.contains("action=1 x=500 y=1000 "))
        } finally { adb.disconnect() }
    }

    @Test fun helperMotionTimesMatchThePageEventClock() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000); clearLogs(automation)
            val points = listOf(
                com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint(300, 800),
                com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint(500, 800),
                com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint(500, 1000)
            )
            val result = LocalGestureReplay(context, adb).execute(points, 1_000, equalSegmentTime = true)
            assertTrue("Gesture did not finish: $result", result.completed && result.releaseConfirmed)
            val output = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I '*:S'").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
            }
            val pageDuration = Regex("action=1 x=500 y=1000 elapsed=(\\d+)").findAll(output).lastOrNull()?.groupValues?.get(1)?.toLongOrNull()
            org.junit.Assert.assertEquals("Device reply must match UP event time", pageDuration, result.eventDurationMs)
        } finally { adb.disconnect() }
    }

    @Test fun legacyNodeGestureVariableUsesCurrentNodeAndRejectsAmbiguity() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            suspend fun launch(duplicate: Boolean) {
                context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .putExtra("legacy_keyboard_fixture", false).putExtra("rapid_click_duplicate", duplicate)
                    .putExtra("log_node_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                delay(1000)
                assertTrue(adb.executeShell("logcat -c") is com.alipay.pi.service.adb.AdbResult.Success)
            }
            suspend fun tree(): String {
                val result = skill.execute(ToolCall("tree", "phone_get_ui_tree", com.google.gson.JsonObject()))
                return runCatching { JsonParser.parseString(result.content).asJsonObject.get("message").asString }.getOrDefault("")
            }
            suspend fun matchingTree(duplicate: Boolean): String = withTimeout(20_000) {
                while (true) {
                    val xml = tree()
                    val match = runCatching { UiClickMatcher.findInXml(xml, UiClickMatcher.Query("b", null, null, exactText = true)) }.getOrNull()
                    if ((duplicate && match is UiClickMatcher.XmlResult.Ambiguous) || (!duplicate && match is UiClickMatcher.XmlResult.Found)) return@withTimeout xml
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE") ""
            }
            suspend fun log() = (adb.executeShell("logcat -d -s SoloPiSyntheticGestureTiming:I '*:S'") as com.alipay.pi.service.adb.AdbResult.Success).output
            val source = """{"caseName":"node-gesture","operationLog":{"steps":[{"stepId":"gesture","operationMethod":{"actionEnum":"GESTURE","encrypt":false,"operationParam":{"gesturePath":"${'$'}{path}","gestureFilter":"1000"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"b"}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, com.google.gson.Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                }
                override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            suspend fun replay() = ReplayRuntimeInterpreter(converted.cases.single().steps,
                mapOf("path" to """[{"x":0.2,"y":0.5},{"x":0.8,"y":0.5}]""")).run(hooks).completed
            launch(true)
            matchingTree(true)
            assertFalse(replay())
            assertFalse(log().contains("action=0 "))
            launch(false)
            val found = UiClickMatcher.findInXml(matchingTree(false), UiClickMatcher.Query("b", null, null, exactText = true)) as UiClickMatcher.XmlResult.Found
            val bounds = found.bounds
            val startX = bounds.left + ((bounds.right - bounds.left) * 0.2f).toInt()
            val endX = bounds.left + ((bounds.right - bounds.left) * 0.8f).toInt()
            assertTrue(replay())
            val output = log()
            assertTrue("Missing expected down at $startX", output.contains("action=0 x=$startX "))
            assertTrue("Missing expected up at $endX", output.contains("action=1 x=$endX "))
        } finally { adb.disconnect() }
    }

    @Test fun legacySegmentVariableControlsActualGestureAndRejectsInvalidTiming() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000); clearLogs(automation)
            fun log() = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I '*:S'").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
            }
            val source = com.google.gson.JsonParser.parseString("""{"caseName":"gesture","operationLog":{"steps":[{"stepId":"gesture","operationMethod":{"actionEnum":"GLOBAL_GESTURE","encrypt":false,"operationParam":{"gesturePath":"[{\"x\":0.4,\"y\":0.6},{\"x\":0.6,\"y\":0.6}]","gestureFilter":"${'$'}{segment}"}}}]}}""").asJsonObject
            val converted = SoloPiCaseConverter.convert(listOf(source))
            assertTrue(converted.error, converted.isSuccess)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            suspend fun run(value: String?): Boolean {
                val hooks = object : ReplayRuntimeInterpreter.Hooks {
                    override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                        val result = skill.execute(ToolCall(step.id, step.toolName, com.google.gson.Gson().toJsonTree(step.arguments).asJsonObject))
                        return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                    }
                    override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                    override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                    override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
                }
                return ReplayRuntimeInterpreter(converted.cases.single().steps, value?.let { mapOf("segment" to it) } ?: emptyMap()).run(hooks).completed
            }
            assertFalse(run(null)); assertFalse(run("0")); assertFalse(run("30001")); assertFalse(run("1.5"))
            assertFalse(log().contains("action=0 "))
            assertTrue(run("1000"))
            val output = log()
            assertTrue(output.contains("action=0 "))
            val up = Regex("action=1 .*?elapsed=(\\d+)").find(output)
            val elapsed = requireNotNull(up?.groupValues?.get(1)?.toLongOrNull())
            assertTrue("Expected roughly one second, observed $elapsed ms", elapsed in 800..1400)
            clearLogs(automation)
            val dynamicSource = source.deepCopy().apply {
                getAsJsonObject("operationLog").getAsJsonArray("steps")[0].asJsonObject.getAsJsonObject("operationMethod")
                    .getAsJsonObject("operationParam").addProperty("gesturePath", "${'$'}{path}")
            }
            val dynamic = SoloPiCaseConverter.convert(listOf(dynamicSource))
            assertTrue(dynamic.error, dynamic.isSuccess)
            suspend fun dynamicPath(path: String): Boolean {
                val hooks = object : ReplayRuntimeInterpreter.Hooks {
                    override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                        val result = skill.execute(ToolCall(step.id, step.toolName, com.google.gson.Gson().toJsonTree(step.arguments).asJsonObject))
                        return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                    }
                    override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                    override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                    override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
                }
                return ReplayRuntimeInterpreter(dynamic.cases.single().steps, mapOf("segment" to "1000", "path" to path)).run(hooks).completed
            }
            assertFalse(dynamicPath("invalid"))
            assertFalse(dynamicPath("""[{"x":"0.2","y":0.6},{"x":0.6,"y":0.6}]"""))
            assertFalse(dynamicPath("""[{"x":0.2,"y":0.6},{"x":1,"y":0.6}]"""))
            val width = context.resources.displayMetrics.widthPixels
            val dynamicStart = (width * 0.2f).toInt()
            assertFalse(log().contains("action=0 x=$dynamicStart "))
            assertTrue(dynamicPath("""[{"x":0.2,"y":0.6},{"x":0.6,"y":0.6}]"""))
            assertTrue(log().contains("action=0 x=$dynamicStart ") && log().contains("action=1 "))
        } finally { adb.disconnect() }
    }

    private fun clearLogs(automation: android.app.UiAutomation) {
        automation.executeShellCommand("logcat -c").use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        }
    }

    @Test fun tapCannotInterruptAnActiveTimedGesture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000); clearLogs(automation)
            fun log() = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
            }
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val gesture = JsonParser.parseString("""{"points":[{"x":503,"y":1400},{"x":503,"y":1200},{"x":503,"y":1200},{"x":503,"y":800}],"offsets_ms":[0,400,5200,6000],"duration_ms":6000}""").asJsonObject
            val first = async { skill.execute(ToolCall("hold", "phone_gesture", gesture)) }
            withTimeout(8_000) { while (!log().contains("action=0 x=503 ")) { if (!first.isActive) error(first.await().content); delay(100) } }
            val tap = skill.execute(ToolCall("competing-tap", "phone_click", JsonParser.parseString("""{"x":700,"y":900}""").asJsonObject))
            assertTrue("Tap should be rejected before injection: ${tap.content}", tap.isError || !JsonParser.parseString(tap.content).asJsonObject.get("success").asBoolean)
            val completed = withTimeout(10_000) { first.await() }
            assertTrue(completed.content, JsonParser.parseString(completed.content).asJsonObject.get("success").asBoolean)
            val output = log().substringAfter("action=0 x=503 ")
            assertTrue(output.contains("action=1 x=503 "))
            assertFalse(output.contains("action=3 "))
            assertFalse(output.contains("action=0 x=700 "))
        } finally { adb.disconnect() }
    }

    @Test fun helperLockRejectsConcurrentSessionUntilRelease() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val target = "com.alipay.pi.test"
            val probe = LiveActivityProbe.open(context, adb, target)
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            suspend fun open() = adb.openLocalHelperStream(DetachedGestureTransport.command(context.applicationInfo.sourceDir, target,
                java.util.UUID.randomUUID().toString().replace("-", "")))
            val first = open()
            assertTrue(first.source.readUtf8LineStrict(256).startsWith("READY 1 "))
            first.sink.writeUtf8("CHECK 1 $activity\n").flush()
            org.junit.Assert.assertEquals("OK 1", first.source.readUtf8LineStrict(256))
            first.sink.writeUtf8("DOWN 2 500 1400\n").flush()
            assertTrue(LocalGestureReplay.parseMotionReply(first.source.readUtf8LineStrict(256), 2, -1, android.os.SystemClock.uptimeMillis()) != null)
            val competing = open()
            val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val reply = pool.submit<String?> { runCatching { competing.source.readUtf8LineStrict(256) }.getOrNull() }.get(5, java.util.concurrent.TimeUnit.SECONDS)
                org.junit.Assert.assertNull("A second helper must not acquire an active pointer", reply)
            } finally { competing.close(); pool.shutdownNow() }
            first.sink.writeUtf8("STOP 3\n").flush()
            org.junit.Assert.assertEquals("STOPPED 3", first.source.readUtf8LineStrict(256))
            assertTrue(first.source.exhausted())
            first.close()
            val next = open()
            assertTrue(next.source.readUtf8LineStrict(256).startsWith("READY 1 "))
            next.sink.writeUtf8("STOP 1\n").flush()
            org.junit.Assert.assertEquals("STOPPED 1", next.source.readUtf8LineStrict(256))
            assertTrue(next.source.exhausted())
            next.close()
        } finally { adb.disconnect() }
    }

    @Test fun concurrentGesturesDoNotInterruptTheActiveTouch() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val firstAdb = AdbManager(context); val secondAdb = AdbManager(context)
        try {
            val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
            firstAdb.connect("127.0.0.1", port); secondAdb.connect("127.0.0.1", port)
            assertTrue(firstAdb.isLocalConnected && secondAdb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000); clearLogs(automation)
            fun log() = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
            }
            val first = PhoneAutomationSkill(context, AdbFallbackExecutor(firstAdb, context))
            val second = PhoneAutomationSkill(context, AdbFallbackExecutor(secondAdb, context))
            val longGesture = JsonParser.parseString("""{"points":[{"x":501,"y":1400},{"x":501,"y":1200},{"x":501,"y":1200},{"x":501,"y":800}],"offsets_ms":[0,400,7200,8000],"duration_ms":8000}""").asJsonObject
            val shortGesture = JsonParser.parseString("""{"points":[{"x":700,"y":1200},{"x":700,"y":800}],"offsets_ms":[0,1000],"duration_ms":1000}""").asJsonObject
            val firstJob = async { first.execute(ToolCall("first", "phone_gesture", longGesture)) }
            withTimeout(8_000) { while (!log().contains("action=0 x=501 ")) { if (!firstJob.isActive) error(firstJob.await().content); delay(100) } }
            val rejected = withTimeout(8_000) { second.execute(ToolCall("second", "phone_gesture", shortGesture)) }
            val secondSucceeded = !rejected.isError && JsonParser.parseString(rejected.content).asJsonObject.get("success").asBoolean
            val firstResult = withTimeout(12_000) { firstJob.await() }
            assertTrue(firstResult.content, JsonParser.parseString(firstResult.content).asJsonObject.get("success").asBoolean)
            val firstLog = log()
            val firstDown = firstLog.indexOf("action=0 x=501 ")
            val firstUp = firstLog.indexOf("action=1 x=501 ", firstDown)
            assertTrue("First gesture was not released: $firstLog", firstDown >= 0 && firstUp > firstDown)
            assertFalse(firstLog.substring(firstDown, firstUp).contains("action=3 "))
            val secondDown = firstLog.indexOf("action=0 x=700", firstDown)
            if (secondSucceeded) assertTrue("Second touch preceded the first release: $firstLog", secondDown > firstUp)
            else {
                org.junit.Assert.assertEquals(-1, secondDown)
                val afterRelease = second.execute(ToolCall("after-release", "phone_gesture", shortGesture))
                assertTrue(afterRelease.content, JsonParser.parseString(afterRelease.content).asJsonObject.get("success").asBoolean)
            }
        } finally { firstAdb.disconnect(); secondAdb.disconnect() }
    }

    @Test fun nextGestureCannotPrecedeDisconnectedPointersCancellation() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val firstAdb = AdbManager(context); val secondAdb = AdbManager(context)
        try {
            val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
            firstAdb.connect("127.0.0.1", port); secondAdb.connect("127.0.0.1", port)
            assertTrue(firstAdb.isLocalConnected && secondAdb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000); clearLogs(automation)
            fun log() = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
            }
            val first = PhoneAutomationSkill(context, AdbFallbackExecutor(firstAdb, context))
            val second = PhoneAutomationSkill(context, AdbFallbackExecutor(secondAdb, context))
            val longGesture = JsonParser.parseString("""{"points":[{"x":502,"y":1400},{"x":502,"y":1200},{"x":502,"y":1200},{"x":502,"y":800}],"offsets_ms":[0,400,9200,10000],"duration_ms":10000}""").asJsonObject
            val shortGesture = JsonParser.parseString("""{"points":[{"x":700,"y":1200},{"x":700,"y":800}],"offsets_ms":[0,1000],"duration_ms":1000}""").asJsonObject
            val firstJob = async { first.execute(ToolCall("first-disconnect", "phone_gesture", longGesture)) }
            withTimeout(8_000) { while (!log().contains("action=0 x=502 ")) { if (!firstJob.isActive) error(firstJob.await().content); delay(100) } }
            firstAdb.disconnect()
            val next = withTimeout(8_000) { second.execute(ToolCall("next", "phone_gesture", shortGesture)) }
            val firstResult = withTimeout(8_000) { firstJob.await() }
            assertFalse(firstResult.content, JsonParser.parseString(firstResult.content).asJsonObject.get("success").asBoolean)
            val output = withTimeout(8_000) { while (true) { val current = log().substringAfter("action=0 x=502 ", ""); if (current.contains("action=3 ")) return@withTimeout current; delay(100) }; @Suppress("UNREACHABLE_CODE") "" }
            val cancel = output.indexOf("action=3 ")
            val nextDown = output.indexOf("action=0 x=700")
            assertTrue("Second DOWN occurred before cancellation: $output", nextDown < 0 || nextDown > cancel)
            if (!next.isError && JsonParser.parseString(next.content).asJsonObject.get("success").asBoolean) assertTrue(nextDown > cancel)
        } finally { firstAdb.disconnect(); secondAdb.disconnect() }
    }

    @Test fun disconnectDuringReplayCancelsHeldPointer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        clearLogs(automation)
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val display = context.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") val metrics = android.util.DisplayMetrics().also { display.getRealMetrics(it) }
            val x = metrics.widthPixels / 2; val y1 = metrics.heightPixels * 3 / 4
            val y2 = metrics.heightPixels * 2 / 3; val y3 = metrics.heightPixels / 3
            val gesture = JsonParser.parseString("""{"points":[{"x":$x,"y":$y1},{"x":$x,"y":$y2},{"x":$x,"y":$y2},{"x":$x,"y":$y3}],"offsets_ms":[0,400,9200,10000],"duration_ms":10000}""").asJsonObject
            val job = async { skill.execute(ToolCall("disconnect-timed", "phone_gesture", gesture)) }
            delay(2500)
            if (!job.isActive) error("Gesture ended before disconnect: ${job.await().content}")
            adb.disconnect()
            val result = withTimeout(8_000) { job.await() }
            assertFalse(result.content, result.isError)
            val parsed = JsonParser.parseString(result.content).asJsonObject
            assertFalse(result.content, parsed.get("success").asBoolean)
            assertFalse(result.content, parsed.get("retryable").asBoolean)
            val output = withTimeout(8_000) {
                while (true) {
                    val log = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I").use { fd ->
                        java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
                    }
                    if (log.contains("action=0 ") && log.substringAfterLast("action=0 ").contains("action=3 ")) return@withTimeout log
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE") ""
            }
            assertTrue("Test page did not receive DOWN", output.contains("action=0 "))
            assertFalse("Disconnected gesture unexpectedly completed", output.substringAfterLast("action=0 ").contains("action=1 "))
        } finally { adb.disconnect() }
    }

    @Test fun detachedPrototypeRejectsWrongToken() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        val guard = "/data/local/tmp/pi-gesture-" + java.util.UUID.randomUUID().toString().replace("-", "")
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val path = context.applicationInfo.sourceDir
            val result = adb.executeShell("umask 077; mkdir '$guard' && CLASSPATH='$path' setsid app_process /system/bin com.alipay.pi.testing.DetachedGestureHelperMain com.alipay.pi.test '$guard' </dev/null >/dev/null 2>&1 &")
            assertTrue(result is com.alipay.pi.service.adb.AdbResult.Success)
            val ready = withTimeout(8_000) {
                while (true) {
                    val read = adb.executeShell("cat '$guard/ready'")
                    if (read is com.alipay.pi.service.adb.AdbResult.Success) return@withTimeout read.output.trim()
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE") ""
            }.split(' ')
            assertTrue(ready.size == 2 && ready[1].matches(Regex("^[0-9a-f]{64}$")))
            val port = ready[0].toInt()
            java.net.Socket("127.0.0.1", port).use { wrong ->
                wrong.soTimeout = 3_000
                val incorrect = (if (ready[1][0] == '0') "1" else "0") + ready[1].substring(1)
                wrong.getOutputStream().write((incorrect + "\n").toByteArray())
                org.junit.Assert.assertEquals(-1, wrong.getInputStream().read())
            }
            java.net.Socket("127.0.0.1", port).use { valid ->
                valid.soTimeout = 5_000
                valid.getOutputStream().write((ready[1] + "\n").toByteArray())
                val input = valid.getInputStream().bufferedReader()
                assertTrue(requireNotNull(input.readLine()).startsWith("READY 1 "))
                valid.getOutputStream().write("STOP 1\n".toByteArray())
                org.junit.Assert.assertEquals("STOPPED 1", input.readLine())
            }
        } finally { adb.disconnect() }
    }

    @Test fun detachedPrototypeCancelsAfterAdbDisconnect() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        clearLogs(automation)
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val target = "com.alipay.pi.test"
            val probe = LiveActivityProbe.open(context, adb, target)
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            val command = DetachedGestureTransport.command(context.applicationInfo.sourceDir, target, java.util.UUID.randomUUID().toString().replace("-", ""))
            val stream = adb.openLocalHelperStream(command)
            val ready = stream.source.readUtf8LineStrict(256)
            assertTrue("Unexpected helper response: $ready", ready.startsWith("READY 1 "))
            stream.sink.writeUtf8("CHECK 1 $activity\n").flush()
            org.junit.Assert.assertEquals("OK 1", stream.source.readUtf8LineStrict(256))
            clearLogs(automation)
            stream.sink.writeUtf8("DOWN 2 500 1400\n").flush()
            assertTrue(LocalGestureReplay.parseMotionReply(stream.source.readUtf8LineStrict(256), 2, -1, android.os.SystemClock.uptimeMillis()) != null)
            adb.disconnect()
            val output = withTimeout(8_000) {
                while (true) {
                    val log = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I").use { fd ->
                        java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
                    }
                    if (log.contains("action=0 ") && log.substringAfterLast("action=0 ").contains("action=3 ")) return@withTimeout log
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE") ""
            }
            assertTrue("Test page did not receive DOWN", output.contains("action=0 "))
            assertFalse("Disconnected gesture unexpectedly completed", output.contains("action=1 "))
        } finally { adb.disconnect() }
    }

    @Test fun silentConnectedHelperCancelsHeldPointer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        clearLogs(automation)
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val target = "com.alipay.pi.test"
            val probe = LiveActivityProbe.open(context, adb, target)
            val activity = try { requireNotNull(probe.current()) } finally { probe.close() }
            val path = context.applicationInfo.sourceDir
            val stream = adb.openLocalHelperStream("CLASSPATH='$path' app_process /system/bin com.alipay.pi.testing.LiveInputHelperMain '$target' gesture")
            assertTrue(stream.source.readUtf8LineStrict(256).startsWith("READY 1 "))
            stream.sink.writeUtf8("CHECK 1 $activity\n").flush()
            org.junit.Assert.assertEquals("OK 1", stream.source.readUtf8LineStrict(256))
            clearLogs(automation)
            stream.sink.writeUtf8("DOWN 2 500 1400\n").flush()
            org.junit.Assert.assertEquals("OK 2", stream.source.readUtf8LineStrict(256))
            val output = withTimeout(7_000) {
                while (true) {
                    val log = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I").use { fd ->
                        java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
                    }
                    if (log.contains("action=0 ") && log.substringAfterLast("action=0 ").contains("action=3 ")) return@withTimeout log
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE") ""
            }
            assertTrue("Test page did not receive DOWN", output.contains("action=0 "))
            assertFalse("Silent gesture unexpectedly completed", output.substringAfterLast("action=0 ").contains("action=1 "))
            stream.close()
        } finally { adb.disconnect() }
    }

    @Test fun longPauseStaysActiveWithHeartbeats() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val gesture = JsonParser.parseString("""{"points":[{"x":500,"y":1400},{"x":500,"y":1200},{"x":500,"y":1200},{"x":500,"y":800}],"offsets_ms":[0,400,5200,6000],"duration_ms":6000}""").asJsonObject
            val result = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context)).execute(ToolCall("long-pause", "phone_gesture", gesture))
            assertFalse(result.content, result.isError)
            assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
        } finally { adb.disconnect() }
    }

    @Test fun rotationDuringAdbGestureFailsWithoutRetry() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String): String = automation.executeShellCommand(command).use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText().trim()
        }
        val previousAuto = shell("settings get system accelerometer_rotation")
        val previousRotation = shell("settings get system user_rotation")
        require(previousAuto in setOf("0", "1") && previousRotation in setOf("0", "1", "2", "3"))
        val adb = AdbManager(context)
        try {
            shell("settings put system accelerometer_rotation 0")
            shell("settings put system user_rotation 0")
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val gesture = JsonParser.parseString("""{"points":[{"x":500,"y":1400},{"x":500,"y":1200},{"x":500,"y":1200},{"x":500,"y":800}],"offsets_ms":[0,400,4200,5000],"duration_ms":5000}""").asJsonObject
            clearLogs(automation)
            val job = async { skill.execute(ToolCall("rotate-timed", "phone_gesture", gesture)) }
            withTimeout(8_000) {
                while (!shell("logcat -d -s SoloPiSyntheticGestureTiming:I").contains("action=0 ")) {
                    if (!job.isActive) error("Gesture ended before rotation: ${job.await().content}")
                    delay(100)
                }
            }
            assertTrue("Gesture should still be active before rotation", job.isActive)
            shell("settings put system user_rotation 1")
            val result = withTimeout(8_000) { job.await() }
            assertFalse(result.content, result.isError)
            val parsed = JsonParser.parseString(result.content).asJsonObject
            assertFalse(result.content, parsed.get("success").asBoolean)
            assertTrue(result.content, parsed.has("retryable"))
            assertFalse(result.content, parsed.get("retryable").asBoolean)
        } finally {
            shell("settings put system user_rotation $previousRotation")
            shell("settings put system accelerometer_rotation $previousAuto")
            adb.disconnect()
        }
    }

    @Test fun cancelledAdbGestureReleasesPointer() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        clearLogs(automation)
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1000)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val gesture = JsonParser.parseString("""{"points":[{"x":504,"y":1400},{"x":504,"y":1200},{"x":504,"y":1200},{"x":504,"y":800}],"offsets_ms":[0,400,4200,5000],"duration_ms":5000}""").asJsonObject
            val job = async { skill.execute(ToolCall("cancel-timed", "phone_gesture", gesture)) }
            fun log() = automation.executeShellCommand("logcat -d -s SoloPiSyntheticGestureTiming:I").use { fd ->
                java.io.FileInputStream(fd.fileDescriptor).bufferedReader().readText()
            }
            withTimeout(8_000) { while (!log().contains("action=0 x=504 ")) { if (!job.isActive) error(job.await().content); delay(100) } }
            delay(300)
            assertTrue("Gesture should still be active before cancellation", job.isActive)
            job.cancelAndJoin()
            val output = withTimeout(5_000) { while (true) { val current = log().substringAfter("action=0 x=504 ", ""); if (current.contains("action=3 ")) return@withTimeout current; delay(100) }; @Suppress("UNREACHABLE_CODE") "" }
            assertFalse("Cancelled gesture unexpectedly completed", output.contains("action=1 "))
        } finally { adb.disconnect() }
    }

    @Test fun adb() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            perform(PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context)))
        } finally { adb.disconnect() }
    }

    @Test fun accessibility() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableTimedAccessibility") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        perform(PhoneAutomationSkill(context), expectedSuccess = false)
    }

    private suspend fun perform(skill: PhoneAutomationSkill, expectedSuccess: Boolean = true) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        delay(1000)
        val args = JsonParser.parseString("""{"points":[{"x":500,"y":1400},{"x":500,"y":1200},{"x":500,"y":1200},{"x":500,"y":800}],"offsets_ms":[0,400,1200,2000],"duration_ms":2000}""").asJsonObject
        val invalid = args.deepCopy().apply { add("offsets_ms", JsonParser.parseString("[0,400,400,2000]")) }
        assertTrue(skill.execute(ToolCall("invalid-timing", "phone_gesture", invalid)).isError)
        val result = skill.execute(ToolCall("timed-gesture", "phone_gesture", args))
        assertFalse(result.content, result.isError)
        org.junit.Assert.assertEquals(result.content, expectedSuccess, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
    }
}
