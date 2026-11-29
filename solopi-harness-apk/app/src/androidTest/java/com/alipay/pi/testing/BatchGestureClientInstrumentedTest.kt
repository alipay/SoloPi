package com.alipay.pi.testing

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import dagger.hilt.android.EntryPointAccessors
import androidx.test.core.app.ApplicationProvider
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BatchGestureClientInstrumentedTest {
    @Test fun savedLegacyGestureReplaysThroughCaseEngine() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        var caseId: String? = null
        var runId: String? = null
        try {
            assertFalse(AccessibilityCoreService.isRunning())
            val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
            withTimeout(10_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", port)
                    if (!app.adbManager.isLocalConnected) delay(200)
                }
            }
            app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val path = (0 until 300).map { mapOf("x" to if (it % 2 == 0) 0.25 else 0.5, "y" to 0.4) }
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "legacy-engine")
                add("operationLog", com.google.gson.JsonObject().apply { add("steps", com.google.gson.JsonArray().apply {
                    add(com.google.gson.JsonObject().apply {
                        addProperty("stepId", "gesture")
                        add("operationMethod", com.google.gson.JsonObject().apply {
                            addProperty("actionEnum", "GLOBAL_GESTURE"); addProperty("encrypt", false)
                            add("operationParam", com.google.gson.JsonObject().apply {
                                addProperty("gesturePath", Gson().toJson(path)); addProperty("gestureFilter", "25")
                            })
                        })
                    })
                }) })
            }.toString()
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            caseId = dependencies.tests().saveCase("legacy gesture engine fixture", "", converted.cases.single().steps, "com.alipay.pi.test")
            val marker = markLog(app.adbManager)
            runId = withTimeout(60_000) { dependencies.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = dependencies.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            val output = logSince(app.adbManager, marker)
            val width = app.resources.displayMetrics.widthPixels
            val waypoint = Regex("action=(?:2|history) x=${width / 2} y=\\d+ elapsed=(\\d+)").find(output)?.groupValues?.get(1)?.toLongOrNull()
            val up = Regex("action=1 x=${width / 2} y=\\d+ elapsed=(\\d+)").find(output)?.groupValues?.get(1)?.toLongOrNull()
            assertTrue("Missing or late waypoint: $output", waypoint != null && waypoint <= 50)
            assertTrue("Missing or late release: $output", up != null && up in 7465L..7500L)
        } finally {
            runId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
            app.adbManager.disconnect()
        }
    }

    @Test fun savedMultiTouchStepReplaysThroughCaseEngine() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        var caseId: String? = null
        var runId: String? = null
        try {
            val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
            withTimeout(10_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", port)
                    if (!app.adbManager.isLocalConnected) delay(200)
                }
            }
            app.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val marker = markLog(app.adbManager)
            val display = app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") val metrics = android.util.DisplayMetrics().also(display::getRealMetrics)
            val a = RecordedMultiTouchCollector.Pointer(0, 300, 800)
            val b = RecordedMultiTouchCollector.Pointer(1, 500, 800)
            val plan = listOf(
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.DOWN, 0, 0, listOf(a)),
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, 100, listOf(a, b)),
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_UP, 0, 300, listOf(a, b)),
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.UP, 0, 400, listOf(b))
            )
            val step = TestStep(toolName = "phone_recorded_multi_touch", arguments = mapOf(
                "plan" to Gson().fromJson(RecordedMultiTouchCodec.encode(plan), Any::class.java)),
                recordedDisplay = RecordedDisplay(metrics.widthPixels, metrics.heightPixels, display.rotation))
            caseId = dependencies.tests().saveCase("multi-touch fixture", "", listOf(step), "com.alipay.pi.test")
            runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
            val report = dependencies.tests().getReportsByRun(runId).single()
            assertEquals(report.errorMsg, TestStatus.PASSED, report.status)
            val output = logSince(app.adbManager, marker)
            assertTrue(output.contains("action=5 ") && output.contains("action=6 ") && output.contains("action=1 "))
        } finally {
            runId?.let { dependencies.tests().deleteRun(it) }
            caseId?.let { dependencies.tests().deleteCase(it) }
            app.adbManager.disconnect()
        }
    }

    @Test fun recordedMultiTouchRunsAndReleasesInput() = runBlocking {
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
            val a = RecordedMultiTouchCollector.Pointer(0, 300, 800)
            val b = RecordedMultiTouchCollector.Pointer(1, 500, 800)
            val plan = listOf(
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.DOWN, 0, 0, listOf(a)),
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, 100, listOf(a, b)),
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.MOVE, 0, 200, listOf(a.copy(y = 850), b.copy(y = 850))),
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_UP, 0, 300, listOf(a.copy(y = 850), b.copy(y = 850))),
                RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.UP, 0, 400, listOf(b.copy(y = 850)))
            )
            val result = LocalBatchGestureReplay(context, adb).executeMulti(plan)
            assertTrue("Multi-touch execution failed: $result", result.completed && result.releaseConfirmed)
            val output = logSince(adb, marker)
            assertTrue(output.contains("action=0 ") && output.contains("action=5 ") &&
                output.contains("action=6 ") && output.contains("action=1 "))
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val arguments = com.google.gson.JsonObject().apply { add("plan", RecordedMultiTouchCodec.encode(plan)) }
            val toolResult = skill.execute(ToolCall("multi-test", "phone_recorded_multi_touch", arguments))
            assertFalse("Recorded step returned an error", toolResult.isError)
            assertTrue("Recorded step failed: ${toolResult.content}", JsonParser.parseString(toolResult.content).asJsonObject.get("success").asBoolean)
            val next = LocalBatchGestureReplay(context, adb).executeTaps(300, 800, 1, 100)
            assertTrue("Input lock not released: $next", next.completed && next.releaseConfirmed)
        } finally { adb.disconnect() }
    }

    @Test fun multiTapCancellationStopsLaterTapsAndReleasesLock() = runBlocking {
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
            val job = async { LocalBatchGestureReplay(context, adb).executeTaps(300, 800, 10, 1000) }
            withTimeout(10_000) { while (!logSince(adb, marker).contains("action=1 x=300 y=800")) delay(25) }
            job.cancelAndJoin()
            delay(1_200)
            val output = logSince(adb, marker)
            assertEquals("Unexpected taps after cancellation: $output", 1, Regex("action=0 x=300 y=800").findAll(output).count())
            val next = LocalBatchGestureReplay(context, adb).executeTaps(300, 800, 1, 100)
            assertTrue("Input lock not released: $next", next.completed && next.releaseConfirmed)
        } finally { adb.disconnect() }
    }

    @Test fun multiTapRejectsCoveredWindowBeforeTouch() = runBlocking {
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
            assertTrue(adb.executeShell("cmd statusbar expand-notifications") is com.alipay.pi.service.adb.AdbResult.Success)
            delay(500)
            val result = LocalBatchGestureReplay(context, adb).executeTaps(300, 800, 3, 100)
            assertFalse("Covered target reported success: $result", result.completed)
            assertTrue("Expected confirmed release: $result", result.mayHaveStarted && result.releaseConfirmed)
            assertFalse(logSince(adb, marker).contains("action=0 x=300 y=800"))
        } finally { adb.executeShell("cmd statusbar collapse"); adb.disconnect() }
    }
    @Test fun legacyDiagonalZigzagPreservesTurnsAndPathBounds() = runBlocking {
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
            delay(1_000)
            val marker = markLog(adb)
            val path = (0 until 40).map { mapOf("x" to if (it % 2 == 0) 0.25 else 0.55, "y" to (0.30 + it * 0.007)) }
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "legacy-diagonal-zigzag")
                add("operationLog", com.google.gson.JsonObject().apply { add("steps", com.google.gson.JsonArray().apply {
                    add(com.google.gson.JsonObject().apply {
                        addProperty("stepId", "gesture")
                        add("operationMethod", com.google.gson.JsonObject().apply {
                            addProperty("actionEnum", "GLOBAL_GESTURE"); addProperty("encrypt", false)
                            add("operationParam", com.google.gson.JsonObject().apply {
                                addProperty("gesturePath", Gson().toJson(path)); addProperty("gestureFilter", "25")
                            })
                        })
                    })
                }) })
            }
            val converted = SoloPiCaseConverter.convert(source.toString())
            assertTrue(converted.error, converted.isSuccess)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                }
                override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            assertTrue("Legacy diagonal replay failed", ReplayRuntimeInterpreter(converted.cases.single().steps).run(hooks).completed)
            val output = logSince(adb, marker)
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            context.getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val points = path.map { ScreenPoint((it.getValue("x").toFloat() * width).toInt(), (it.getValue("y").toFloat() * height).toInt()) }
            val moves = Regex("action=(?:2|history) x=(\\d+) y=(\\d+) elapsed=(\\d+)").findAll(output)
                .map { Triple(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toLong()) }.toList()
            assertTrue("No movement recorded", moves.isNotEmpty())
            assertTrue("Movement escaped the trajectory bounds", moves.all {
                it.first in points.minOf { p -> p.x }..points.maxOf { p -> p.x } &&
                    it.second in (points.first().y - 2)..(points.last().y + 2)
            })
            fun distanceToSegment(x: Int, y: Int, a: ScreenPoint, b: ScreenPoint): Double {
                val dx = (b.x - a.x).toDouble(); val dy = (b.y - a.y).toDouble()
                val factor = (((x - a.x) * dx + (y - a.y) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
                return kotlin.math.hypot(x - (a.x + factor * dx), y - (a.y + factor * dy))
            }
            assertTrue("Movement deviated from nearby path segments", moves.all { (x, y, time) ->
                val segment = (time / 25L).toInt().coerceIn(0, 38)
                (maxOf(0, segment - 1)..minOf(38, segment + 1)).any {
                    distanceToSegment(x, y, points[it], points[it + 1]) <= 3.0
                }
            })
            for (index in 1 until 39) {
                val target = points[index]
                assertTrue("Turn $index not observed near ${index * 25}ms", moves.any {
                    kotlin.math.abs(it.first - target.x) <= 2 && kotlin.math.abs(it.second - target.y) <= 2 &&
                        kotlin.math.abs(it.third - index * 25L) <= 10L
                })
            }
            val end = points.last()
            val up = Regex("action=1 x=${end.x} y=${end.y} elapsed=(\\d+)").find(output)?.groupValues?.get(1)?.toLongOrNull()
            assertTrue("Missing or late release", up != null && up in 965L..1_000L)
        } finally { adb.disconnect() }
    }

    @Test fun legacyThreeHundredPointReplayPreservesEveryTurnWithinTheScreenBounds() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            if (args.getString("legacyAccessibility") == "1") {
                adb.executeShell("settings delete secure enabled_accessibility_services")
                adb.executeShell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
                adb.executeShell("settings put secure accessibility_enabled 1")
                withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            } else assertFalse(AccessibilityCoreService.isRunning())
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val marker = markLog(adb)
            val path = (0 until 300).map { mapOf("x" to if (it % 2 == 0) 0.25 else 0.55, "y" to 0.45) }
            val source = com.google.gson.JsonObject().apply {
                addProperty("caseName", "legacy-300-point")
                add("operationLog", com.google.gson.JsonObject().apply { add("steps", com.google.gson.JsonArray().apply {
                    add(com.google.gson.JsonObject().apply {
                        addProperty("stepId", "gesture")
                        add("operationMethod", com.google.gson.JsonObject().apply {
                            addProperty("actionEnum", "GLOBAL_GESTURE"); addProperty("encrypt", false)
                            add("operationParam", com.google.gson.JsonObject().apply {
                                addProperty("gesturePath", Gson().toJson(path)); addProperty("gestureFilter", "25")
                            })
                        })
                    })
                }) })
            }
            val converted = SoloPiCaseConverter.convert(source.toString())
            assertTrue(converted.error, converted.isSuccess)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                }
                override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            assertTrue("Legacy replay failed", ReplayRuntimeInterpreter(converted.cases.single().steps).run(hooks).completed)
            val output = logSince(adb, marker)
            val down = requireNotNull(Regex("action=0 x=(\\d+) y=(\\d+) elapsed=0").find(output))
            val low = down.groupValues[1].toInt()
            val y = down.groupValues[2].toInt()
            val high = (context.resources.displayMetrics.widthPixels * 0.55f).toInt()
            val moves = Regex("action=(?:2|history) x=(\\d+) y=(\\d+) elapsed=(\\d+)").findAll(output)
                .map { Triple(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toLong()) }.toList()
            assertTrue("No movement recorded", moves.isNotEmpty())
            assertTrue("Movement escaped the recorded path", moves.all { it.first in low..high && it.second == y })
            for (index in 1 until 299) {
                val expectedX = if (index % 2 == 0) low else high
                assertTrue("Turn $index not observed near ${index * 25}ms", moves.any {
                    it.first == expectedX && kotlin.math.abs(it.third - index * 25L) <= 10L
                })
            }
            val up = Regex("action=1 x=$high y=$y elapsed=(\\d+)").find(output)?.groupValues?.get(1)?.toLongOrNull()
            assertTrue("Missing or late release", up != null && up in 7465L..7_500L)
        } finally { adb.disconnect() }
    }

    @Test fun legacyCaseUsesGuardedBatchThroughTheRealSkill() = runBlocking {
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
            delay(1_000)
            val source = """{"caseName":"legacy-batch","operationLog":{"steps":[{"stepId":"gesture","operationMethod":{"actionEnum":"GLOBAL_GESTURE","encrypt":false,"operationParam":{"gesturePath":"[{\"x\":0.25,\"y\":0.4},{\"x\":0.5,\"y\":0.4},{\"x\":0.5,\"y\":0.5}]","gestureFilter":"${'$'}{segment}"}}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                }
                override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            suspend fun run() = ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("segment" to "25")).run(hooks).completed
            val marker = markLog(adb)
            assertTrue("Legacy gesture failed", run())
            val output = logSince(adb, marker)
            val width = context.resources.displayMetrics.widthPixels
            val waypoint = Regex("action=(?:2|history) x=${width / 2} y=\\d+ elapsed=(\\d+)").find(output)?.groupValues?.get(1)?.toLongOrNull()
            val up = Regex("action=1 x=${width / 2} y=\\d+ elapsed=(\\d+)").find(output)?.groupValues?.get(1)?.toLongOrNull()
            assertTrue("Missing or late waypoint: $output", waypoint != null && waypoint <= 50)
            assertTrue("Missing or late release: $output", up != null && up <= 75)
            val down = requireNotNull(Regex("action=0 x=(\\d+) y=(\\d+) elapsed=0").find(output))
            val startX = down.groupValues[1].toInt()
            val startY = down.groupValues[2].toInt()
            val endY = requireNotNull(Regex("action=1 x=${width / 2} y=(\\d+) elapsed=\\d+").find(output)).groupValues[1].toInt()
            val moves = Regex("action=(?:2|history) x=(\\d+) y=(\\d+) elapsed=\\d+").findAll(output).toList()
            assertTrue("No recorded movement: $output", moves.isNotEmpty())
            assertTrue("Movement exceeded gesture bounds: $output", moves.all {
                it.groupValues[1].toInt() in startX..(width / 2) && it.groupValues[2].toInt() in startY..endY
            })
            val blockedMarker = markLog(adb)
            assertTrue(adb.executeShell("cmd statusbar expand-notifications") is com.alipay.pi.service.adb.AdbResult.Success)
            delay(500)
            assertFalse("Covered legacy gesture unexpectedly passed", run())
            assertFalse("Covered legacy gesture injected input", logSince(adb, blockedMarker).contains("action=0 "))
        } finally {
            adb.executeShell("cmd statusbar collapse")
            adb.disconnect()
        }
    }

    @Test fun editablePageDoesNotBlockUnrelatedGesture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableTimedAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_unicode_input_fixture", false).putExtra("keep_input_unfocused", true)
                .putExtra("log_synthetic_gesture_timing", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val marker = markLog(adb)
            val points = listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000))
            val result = LocalBatchGestureReplay(context, adb).execute(points, 300)
            assertTrue("Editable page unexpectedly blocked: $result", result.completed && result.releaseConfirmed)
            assertTrue("Target did not receive the gesture", logSince(adb, marker).contains("action=1 x=500 y=1000 "))
        } finally { adb.disconnect() }
    }

    @Test fun notificationShadeDuringGestureStopsAndReleases() = runBlocking {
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
            suspend fun log(): String = logSince(adb, marker)
            val points = listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000))
            val job = async { LocalBatchGestureReplay(context, adb).execute(points, 8_000) }
            withTimeout(10_000) { while (!log().contains("action=0 x=300 y=800")) delay(25) }
            assertTrue(adb.executeShell("cmd statusbar expand-notifications") is com.alipay.pi.service.adb.AdbResult.Success)
            val result = withTimeout(10_000) { job.await() }
            assertFalse("Covered gesture reported success: $result", result.completed)
            assertTrue("Release not confirmed: $result", result.releaseConfirmed)
            withTimeout(5_000) { while (!log().contains("action=3 ")) delay(25) }
        } finally {
            adb.executeShell("cmd statusbar collapse")
            adb.disconnect()
        }
    }

    @Test fun notificationShadeBlocksBatchBeforeTouch() = runBlocking {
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
            assertTrue(adb.executeShell("cmd statusbar expand-notifications") is com.alipay.pi.service.adb.AdbResult.Success)
            delay(500)
            val points = listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000))
            val result = LocalBatchGestureReplay(context, adb).execute(points, 50)
            val output = logSince(adb, marker)
            assertFalse("Covered target reported success: $result", result.completed)
            assertTrue("Expected helper to confirm the rejected touch was released: $result", result.mayHaveStarted && result.releaseConfirmed)
            assertFalse("Input reached target while covered: $output", output.contains("action=0 x=300 y=800"))
        } finally {
            adb.executeShell("cmd statusbar collapse")
            adb.disconnect()
        }
    }

    @Test fun clientRunsShortGestureAndConfirmsRelease() = runBlocking {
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
            val points = listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000))
            val result = LocalBatchGestureReplay(context, adb).execute(points, 50)
            val output = logSince(adb, marker)
            assertTrue("Batch failed: $result / $output", result.completed && result.mayHaveStarted && result.releaseConfirmed)
            val turn = Regex("action=(?:2|history) x=500 y=800 elapsed=(\\d+)").findAll(output).lastOrNull()?.groupValues?.get(1)?.toLongOrNull()
            val up = Regex("action=1 x=500 y=1000 elapsed=(\\d+)").findAll(output).lastOrNull()?.groupValues?.get(1)?.toLongOrNull()
            println("BATCH_GUARDED_TIMING turn=$turn up=$up")
            assertTrue("Invalid waypoint: $output", turn != null && turn <= 50)
            assertTrue("Invalid release: $output", up != null && up <= 75)
        } finally { adb.disconnect() }
    }

    @Test fun cancelledClientReleasesThePointerAndLock() = runBlocking {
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
            suspend fun log(): String = logSince(adb, marker)
            val points = listOf(ScreenPoint(300, 800), ScreenPoint(500, 800), ScreenPoint(500, 1000))
            val job = async { LocalBatchGestureReplay(context, adb).execute(points, 8_000) }
            withTimeout(10_000) { while (!log().contains("action=0 x=300 y=800")) delay(25) }
            job.cancelAndJoin()
            withTimeout(5_000) { while (!log().contains("action=3 ")) delay(25) }
            val next = LocalBatchGestureReplay(context, adb).execute(points, 1_000)
            assertTrue("Input lock not released: $next", next.completed && next.releaseConfirmed)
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
