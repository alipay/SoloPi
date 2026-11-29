package com.alipay.pi.testing

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.ToastEventTracker
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyEmptyIdInstrumentedTest {
    @Test fun explicitClickPointRejectsCoveringPeerButAllowsDistantOverlap() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePointOverlap") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        fun openFixture(passive: Boolean) = context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.UiTreeFixtureActivity")
            .putExtra("point_overlap_fixture", true).putExtra("passive_overlap", passive).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        openFixture(false)
        val skill = PhoneAutomationSkill(context)
        suspend fun tree() = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
        withTimeout(10_000) { while (!tree().contains("overlap-target")) delay(50) }
        suspend fun click(y: Double) = skill.execute(ToolCall("click", "phone_click_element_at", JsonObject().apply {
            addProperty("desc", "overlap-target"); addProperty("legacy_node", true); addProperty("legacy_accessibility_node", true)
            addProperty("fraction_x", 0.5); addProperty("fraction_y", y)
        }))
        val blocked = click(0.9)
        assertTrue("A point covered by an unrelated peer must be rejected", blocked.isError || !runCatching { JsonParser.parseString(blocked.content).asJsonObject.get("success").asBoolean }.getOrDefault(false))
        assertTrue(tree().contains("overlap-clicks:0"))
        val safe = click(0.25)
        assertFalse(safe.content, safe.isError)
        assertTrue(safe.content, JsonParser.parseString(safe.content).asJsonObject.get("success").asBoolean)
        withTimeout(5_000) { while (!tree().contains("overlap-clicks:1")) delay(50) }
        openFixture(true)
        withTimeout(10_000) { while (!tree().contains("overlap-clicks:0")) delay(50) }
        val semantic = click(0.9)
        assertFalse(semantic.content, semantic.isError)
        assertTrue(semantic.content, JsonParser.parseString(semantic.content).asJsonObject.get("success").asBoolean)
        withTimeout(5_000) { while (!tree().contains("overlap-clicks:1")) delay(50) }
    }
    @Test fun multiClickUsesStartToStartIntervalOnAdb() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableMultiClickTiming") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", false).putExtra("rapid_click_timing", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree() = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
            withTimeout(15_000) { while (!tree().contains("Result:")) delay(100) }
            val defaultTiming = args.getString("defaultTiming") == "1"
            val result = if (defaultTiming) {
                val source = """{"caseName":"multi-click-timing","operationLog":{"steps":[{"stepId":"multi","operationMethod":{"actionEnum":"MULTI_CLICK","encrypt":false,"operationParam":{"text":"3"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","description":"timed-multiclick-target"}}]}}"""
                val converted = SoloPiCaseConverter.convert(source)
                assertTrue(converted.error, converted.isSuccess)
                val step = converted.cases.single().steps.single()
                skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
            } else skill.execute(ToolCall("multi", "phone_multi_click_element", JsonObject().apply {
                addProperty("desc", "timed-multiclick-target"); addProperty("count", 3); addProperty("interval_ms", 300)
            }))
            assertFalse(result.content, result.isError)
            assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            val content = tree()
            val times = requireNotNull(Regex("Result:\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)").find(content))
                .groupValues.drop(1).map(String::toLong)
            val intervals = times.zipWithNext { a, b -> b - a }
            println("MULTICLICK_INTERVALS_MS=$intervals")
            assertTrue("Unexpected click intervals: $intervals", intervals.all { it in (if (defaultTiming) 60L..2_000L else 250L..650L) })
        } finally { adb.disconnect() }
    }

    @Test fun legacyWebViewXpathRunsThroughAdbFallback() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableLegacyWebAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.UiTreeFixtureActivity")
                .putExtra("real_webview_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree() = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
            withTimeout(20_000) { while (!tree().contains("LegacyWebFixtureLabel")) delay(100) }
            val source = """{"caseName":"webview-xpath-adb","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","xpath":"//android.widget.Button[@description='LegacyWebFixtureLabel']"}}]}}"""
            val conversion = SoloPiCaseConverter.convert(source)
            assertTrue(conversion.error, conversion.isSuccess)
            val marker = "WEB_" + java.util.UUID.randomUUID().toString().replace("-", "")
            assertTrue(adb.executeShell("log -t SoloPiWebFixture $marker") is com.alipay.pi.service.adb.AdbResult.Success)
            var lastResult = ""
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    lastResult = result.content
                    return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                }
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            val replay = ReplayRuntimeInterpreter(conversion.cases.single().steps, emptyMap()).run(hooks)
            assertTrue(lastResult.ifEmpty { "Replay failed before action" }, replay.completed)
            val clicked = kotlinx.coroutines.withTimeoutOrNull(5_000) {
                while (true) {
                    val logs = (adb.executeShell("logcat -d -s SoloPiWebFixture:I '*:S'") as? com.alipay.pi.service.adb.AdbResult.Success)?.output.orEmpty()
                    if (logs.substringAfter(marker, "").contains("clicked")) return@withTimeoutOrNull true
                    delay(100)
                }
            }
            assertTrue("WebView did not confirm click: $lastResult", clicked == true)
        } finally { adb.disconnect() }
    }

    @Test fun legacyWebViewXpathRunsThroughReplayAndSkill() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLegacyWebView") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        for (command in listOf("settings delete secure enabled_accessibility_services",
            "settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService",
            "settings put secure accessibility_enabled 1")) {
            automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
        }
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.UiTreeFixtureActivity")
            .putExtra("real_webview_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val skill = PhoneAutomationSkill(context)
        suspend fun tree() = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
        fun findWebNode(node: android.view.accessibility.AccessibilityNodeInfo, inWeb: Boolean): Pair<String, String>? {
            val web = inWeb || node.className?.toString() == "android.webkit.WebView"
            val text = node.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()
            if (web && node.className?.toString() != "android.webkit.WebView" &&
                ((text == "LegacyWebFixtureLabel" && description.isEmpty()) || (description == "LegacyWebFixtureLabel" && text.isEmpty()))) {
                return node.className.toString() to if (text.isNotEmpty()) "description" else "text"
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = try { findWebNode(child, web) } finally { child.recycle() }
                if (found != null) return found
            }
            return null
        }
        var webNode: Pair<String, String>? = null
        withTimeout(20_000) {
            while (webNode == null) {
                val root = AccessibilityCoreService.instance?.getActiveWindowRoot()
                if (root != null) webNode = try { findWebNode(root, false) } finally { root.recycle() }
                if (webNode == null) delay(100)
            }
        }
        delay(1_000) // Let the WebView's initial accessibility tree and window transition settle.
        val (nodeClass, missingField) = requireNotNull(webNode)
        val source = """{"caseName":"webview-xpath","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","xpath":"//$nodeClass[@$missingField='LegacyWebFixtureLabel']"}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        val xpath = "//$nodeClass[@$missingField='LegacyWebFixtureLabel']"
        val match = com.alipay.pi.service.accessibility.UIQuerier().findXpathMatch(xpath, android.view.Display.DEFAULT_DISPLAY,
            legacyQuery = com.alipay.pi.service.accessibility.UiLocator.NodeQuery(xpath = xpath))
        val allMatch = com.alipay.pi.service.accessibility.UIQuerier().findXpathMatch(xpath, android.view.Display.DEFAULT_DISPLAY,
            includeInvisible = true, requireEnabled = false, legacyQuery = com.alipay.pi.service.accessibility.UiLocator.NodeQuery(xpath = xpath))
        val matchBounds = android.graphics.Rect().also { allMatch.node?.getBoundsInScreen(it) }
        try { assertTrue("WebView match: available=${match.windowAvailable}, count=${match.count}, all=${allMatch.count}, visible=${allMatch.node?.isVisibleToUser}, enabled=${allMatch.node?.isEnabled}, bounds=$matchBounds, xpath=$xpath", match.windowAvailable && match.count == 1) }
        finally { match.node?.recycle(); allMatch.node?.recycle() }
        val unobscured = com.alipay.pi.service.accessibility.UIQuerier().findXpathMatch(xpath, android.view.Display.DEFAULT_DISPLAY,
            legacyQuery = com.alipay.pi.service.accessibility.UiLocator.NodeQuery(xpath = xpath), requireUnobscured = true)
        try { assertTrue("WebView visibility: available=${unobscured.windowAvailable}, count=${unobscured.count}", unobscured.windowAvailable && unobscured.count == 1) }
        finally { unobscured.node?.recycle() }
        var lastResult = ""
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean {
                val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                lastResult = result.content
                return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
            }
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
        }
        val replay = ReplayRuntimeInterpreter(conversion.cases.single().steps, emptyMap()).run(hooks)
        assertTrue(lastResult.ifEmpty { "Replay failed before executing action" }, replay.completed)
        withTimeout(5_000) { while (!tree().contains("LegacyWebFixtureClicked")) delay(100) }
        if (InstrumentationRegistry.getArguments().getString("disposableLegacyWebRoom") == "1") {
            val dependencies = dagger.hilt.android.EntryPointAccessors.fromApplication(context, com.alipay.pi.debug.PhoneGateTestEntryPoint::class.java)
            val repository = dependencies.tests()
            val caseId = "webview-replay-${java.util.UUID.randomUUID()}"
            var runId: String? = null
            try {
                repository.saveCase(caseId, "Disposable WebView replay", conversion.cases.single().steps, id = caseId)
                context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.UiTreeFixtureActivity")
                    .putExtra("real_webview_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                withTimeout(20_000) { while (!tree().contains("LegacyWebFixtureLabel")) delay(100) }
                delay(1_000)
                runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false))
                val report = repository.getReportsByRun(runId).single()
                assertEquals("Report error: ${report.errorMsg} ${report.stepsResultJson}", "passed", report.status)
                withTimeout(5_000) { while (!tree().contains("LegacyWebFixtureClicked")) delay(100) }
            } finally {
                runId?.let { id -> repository.getReportsByRun(id).forEach { repository.deleteReport(it.id) } }
                repository.deleteCase(caseId)
            }
        }
    }

    @Test fun storedLocatorModeUsesAccessibilityProviderOnlyAfterSwitchBack() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableStoredMode") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        for (command in listOf("settings delete secure enabled_accessibility_services",
            "settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService",
            "settings put secure accessibility_enabled 1")) {
            automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
        }
        withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_empty_desc_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val skill = PhoneAutomationSkill(context)
        suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
        withTimeout(10_000) { while (!tree().contains("empty-desc-target")) delay(100) }
        suspend fun replay(switchBack: Boolean): ReplayRuntimeInterpreter.Result {
            val back = if (switchBack) """,{"stepId":"back","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"accessibilityMode"}}}""" else ""
            val log = """{"steps":[{"stepId":"mode","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"captureMode"}}}$back,{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-desc-target","description":"named"}}]}"""
            val source = JsonObject().apply { addProperty("caseName", "stored-mode"); addProperty("caseDesc", ""); addProperty("operationLog", log) }
            val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
                it.copy(arguments = it.arguments - "legacy_node_mode" - "legacy_node_missing")
            }
            val stored = TestCaseEntity(name = "stored-mode", intent = "", stepsJson = Gson().toJson(old), legacyOperationLog = log)
            val restored = LegacyActionReplayUpgrade.apply(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)), old)
            return ReplayRuntimeInterpreter(restored).run(object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                }
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            })
        }
        assertFalse(replay(false).completed)
        assertFalse(tree().contains("named-desc-clicked"))
        assertTrue(replay(true).completed)
        assertTrue(tree().contains("named-desc-clicked"))
    }

    @Test fun indexedXpathClicksFirstNodeAcrossContainers() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableXpathOrder") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        for (command in listOf("settings delete secure enabled_accessibility_services",
            "settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService",
            "settings put secure accessibility_enabled 1")) {
            automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
        }
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_xpath_order_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val skill = PhoneAutomationSkill(context)
        withTimeout(15_000) {
            while (!skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content.contains("xpath second")) delay(100)
        }
        val source = """{"caseName":"xpath-order","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.Button","xpath":"//android.widget.Button[1]"}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean {
                val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
            }
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
        }
        val invalid = SoloPiCaseConverter.convert(source.replace("//android.widget.Button[1]", "///android.widget.Button[1]"))
        assertTrue(invalid.error, invalid.isSuccess)
        assertFalse(ReplayRuntimeInterpreter(invalid.cases.single().steps, emptyMap()).run(hooks).completed)
        val before = skill.execute(ToolCall("tree-before", "phone_get_ui_tree", JsonObject())).content
        assertFalse(before, before.contains("xpath first clicked") || before.contains("xpath second clicked"))
        assertTrue(ReplayRuntimeInterpreter(conversion.cases.single().steps, emptyMap()).run(hooks).completed)
        var tree = ""
        withTimeout(5_000) {
            do {
                tree = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
                if (!tree.contains("xpath first clicked") && !tree.contains("xpath second clicked")) delay(100)
            } while (!tree.contains("xpath first clicked") && !tree.contains("xpath second clicked"))
        }
        assertTrue(tree, tree.contains("xpath first clicked"))
        assertFalse(tree, tree.contains("xpath second clicked"))
    }

    @Test fun legacyLoopCountVariableIsFixedOnEntry() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLegacyLoop") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val skill = PhoneAutomationSkill(context)
        val source = """{"caseName":"loop","operationLog":{"steps":[
            {"stepId":"loop","operationMethod":{"actionEnum":"WHILE","encrypt":false,"operationParam":{"check":"loop::${'$'}{count}","scope":"${'$'}{size}"}}},
            {"stepId":"change","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"count","allocValue":"0","allocType":"0"}}},
            {"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        var calls = 0
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean {
                calls++
                val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
            }
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
        }
        val result = ReplayRuntimeInterpreter(conversion.cases.single().steps, mapOf("count" to "2", "size" to "2")).run(hooks)
        assertTrue(result.completed)
        assertEquals(2, calls)
        assertEquals("0", result.variables["count"])
        assertFalse(ReplayRuntimeInterpreter(conversion.cases.single().steps, mapOf("size" to "2")).run(hooks).completed)
        assertFalse(ReplayRuntimeInterpreter(conversion.cases.single().steps, mapOf("count" to "2")).run(hooks).completed)
        assertEquals(2, calls)
    }

    @Test fun nodeAssertionsUseCurrentLocatorVariables() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEmptyIdAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(15_000) {
                while (!skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content.contains("Result:")) delay(100)
            }
            val source = """{"caseName":"node-vars","operationLog":{"steps":[
                {"stepId":"read","operationMethod":{"actionEnum":"LET_NODE","encrypt":false,"operationParam":{"allocKey":"${'$'}{name}","allocValue":"${'$'}{node.text}","allocType":"${'$'}{kind}"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"${'$'}{target}"}},
                {"stepId":"change","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"target","allocValue":"b"}}},
                {"stepId":"number","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"sum","allocValue":"2+3","allocType":"${'$'}{numberKind}"}}},
                {"stepId":"assert","operationMethod":{"actionEnum":"ASSERT","encrypt":false,"operationParam":{"assertInputContent":"b","assertMode":"assert_accurate"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"${'$'}{target}"}},
                {"stepId":"if","operationMethod":{"actionEnum":"IF","encrypt":false,"operationParam":{"check":"${'$'}{predicate}","scope":"1","assertInputContent":"b","assertMode":"assert_accurate"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"${'$'}{target}"}},
                {"stepId":"wait","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"500"}}}]}}"""
            val conversion = SoloPiCaseConverter.convert(source)
            assertTrue(conversion.error, conversion.isSuccess)
            val observed = mutableListOf<String>()
            var calls = 0
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean {
                    calls++
                    val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                    return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
                }
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? {
                    val result = skill.execute(ToolCall("node", "phone_get_element", Gson().toJsonTree(locator).asJsonObject))
                    if (result.isError) return null
                    val node = runCatching { JsonParser.parseString(result.content).asJsonObject.getAsJsonObject("node") }.getOrNull() ?: return null
                    val fields = node.entrySet().associate { it.key to it.value.asString }
                    observed += fields.getValue("text")
                    return fields
                }
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            val result = ReplayRuntimeInterpreter(conversion.cases.single().steps,
                mapOf("target" to "A", "name" to "saved", "kind" to "1", "numberKind" to "0", "predicate" to "assert::assert")).run(hooks)
            assertTrue(result.completed)
            assertEquals("A", result.variables["saved"])
            assertEquals("5", result.variables["sum"])
            assertEquals(listOf("A", "b", "b"), observed)
            assertEquals(1, calls)
            val invalid = ReplayRuntimeInterpreter(conversion.cases.single().steps,
                mapOf("target" to "A", "name" to "saved", "kind" to "1", "numberKind" to "0", "predicate" to "assert::unknown")).run(hooks)
            assertFalse(invalid.completed)
            assertEquals(1, calls)
        } finally { adb.disconnect() }
    }

    @Test fun toastAssertionVariableUsesActualSelectedComparison() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableAssertionModeAccessibility") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val tracker = ToastEventTracker()
        tracker.record("SoloPi AI", "com.alipay.pi.test")
        val skill = PhoneAutomationSkill(context, toastEventTracker = tracker)
        val source = """{"caseName":"toast","operationLog":{"steps":[{"stepId":"toast","operationMethod":{"actionEnum":"ASSERT_TOAST","encrypt":false,"operationParam":{"assertInputContent":"SoloPi","assertMode":"${'$'}{mode}"}}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        suspend fun run(mode: String?): Boolean {
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean {
                    val arguments = Gson().toJsonTree(step.arguments).asJsonObject.apply {
                        addProperty("timeout_ms", 0); addProperty("lookback_ms", 30_000)
                    }
                    val result = skill.execute(ToolCall(step.id, step.toolName, arguments))
                    return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                }
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            return ReplayRuntimeInterpreter(conversion.cases.single().steps, mode?.let { mapOf("mode" to it) } ?: emptyMap()).run(hooks).completed
        }
        assertTrue(run("assert_contain"))
        assertFalse(run("assert_accurate"))
        assertFalse(run("unknown"))
        assertFalse(run(null))
    }

    @Test fun exactRecordedTextWorksWithAdbAndRejectsDuplicates() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEmptyIdAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            fun launch(duplicate: Boolean) = context.startActivity(Intent()
                .setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", false).putExtra("rapid_click_duplicate", duplicate)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
            suspend fun click(): com.alipay.pi.skill.ToolResult = skill.execute(ToolCall("click", "phone_click_element",
                JsonObject().apply { addProperty("text", "b"); addProperty("exact_text", true) }))
            launch(false)
            withTimeout(10_000) { while (!tree().contains("Result:")) delay(100) }
            repeat(2) {
                val result = click()
                assertFalse(result.content, result.isError)
                assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            }
            assertTrue(tree().contains("Result: bb"))
            launch(true)
            withTimeout(10_000) { while (!tree().contains("Result:")) delay(100) }
            val duplicate = click()
            assertTrue(duplicate.content, duplicate.isError || !JsonParser.parseString(duplicate.content).asJsonObject.get("success").asBoolean)
            assertFalse(tree().contains("wrong"))
        } finally { adb.disconnect() }
    }

    @Test fun advancedInitialModePreventsWrongNodeClickUntilSwitched() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEmptyIdAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_empty_desc_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
            withTimeout(10_000) { while (!tree().contains("empty-desc-target")) delay(100) }
            suspend fun replay(switchBack: Boolean, dynamic: Boolean = false, mode: String? = null): ReplayRuntimeInterpreter.Result {
                val value = if (dynamic) "${'$'}{mode}" else "accessibilityMode"
                val back = if (switchBack) """{"stepId":"back","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"$value"}}},""" else ""
                val source = """{"caseName":"initial-mode","advanceSettings":{"descriptorMode":"captureMode"},"operationLog":{"steps":[$back{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-desc-target","description":"named"}}]}}"""
                val conversion = SoloPiCaseConverter.convert(source)
                assertTrue(conversion.error, conversion.isSuccess)
                return ReplayRuntimeInterpreter(conversion.cases.single().steps, mode?.let { mapOf("mode" to it) } ?: emptyMap()).run(object : ReplayRuntimeInterpreter.Hooks {
                    override suspend fun execute(step: TestStep): Boolean {
                        val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                        return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                    }
                    override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                    override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                    override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
                })
            }
            assertFalse(replay(false).completed)
            assertFalse(tree().contains("named-desc-clicked"))
            assertFalse(replay(true, dynamic = true).completed)
            assertFalse(tree().contains("named-desc-clicked"))
            assertTrue(replay(true, dynamic = true, mode = "accessibilityMode").completed)
            assertTrue(tree().contains("named-desc-clicked"))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_empty_desc_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!tree().contains("empty-desc-target")) delay(100) }
            assertTrue(replay(true).completed)
            assertTrue(tree().contains("named-desc-clicked"))
        } finally { adb.disconnect() }
    }

    @Test fun zeroHeightAssistantSelectsActualNode() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEmptyIdAdb") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", requireNotNull(args.getString("localAdbPort")?.toIntOrNull()))
            assertTrue(adb.isLocalConnected)
            assertFalse(AccessibilityCoreService.isRunning())
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_empty_desc_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
            withTimeout(10_000) { while (!tree().contains("empty-desc-target")) delay(100) }
            val source = """{"caseName":"zero-height","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-desc-target","assistantNodes":[{"className":"android.widget.TextView","description":"named"}]}}]}}"""
            val conversion = SoloPiCaseConverter.convert(source)
            assertTrue(conversion.error, conversion.isSuccess)
            val step = conversion.cases.single().steps.single()
            val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
            assertFalse(result.content, result.isError)
            assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            val after = tree()
            assertTrue(after.contains("named-desc-clicked"))
            assertFalse(after.contains("empty-desc-clicked"))
        } finally { adb.disconnect() }
    }

    @Test fun storedLocatorModeBlocksWrongProviderAndAllowsRestoredProvider() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEmptyIdAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port); assertTrue(adb.isLocalConnected)
            val skill = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_empty_desc_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
            withTimeout(10_000) { while (!tree().contains("empty-desc-target")) delay(100) }
            suspend fun replay(switchBack: Boolean): ReplayRuntimeInterpreter.Result {
                val back = if (switchBack) """,{"stepId":"back","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"accessibilityMode"}}}""" else ""
                val log = """{"steps":[{"stepId":"mode","operationMethod":{"actionEnum":"CHANGE_MODE","encrypt":false,"operationParam":{"descriptorMode":"captureMode"}}}$back,{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-desc-target","description":"named"}}]}"""
                val source = JsonObject().apply { addProperty("caseName", "stored-mode"); addProperty("caseDesc", ""); addProperty("operationLog", log) }
                val old = SoloPiCaseConverter.convert(listOf(source)).cases.single().steps.map {
                    it.copy(arguments = it.arguments - "legacy_node_mode" - "legacy_node_missing")
                }
                val stored = TestCaseEntity(name = "stored-mode", intent = "", stepsJson = Gson().toJson(old), legacyOperationLog = log)
                val restored = LegacyActionReplayUpgrade.apply(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)), old)
                return ReplayRuntimeInterpreter(restored).run(object : ReplayRuntimeInterpreter.Hooks {
                    override suspend fun execute(step: TestStep): Boolean {
                        val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                        return !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
                    }
                    override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                    override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                    override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
                })
            }
            assertFalse(replay(false).completed)
            assertFalse(tree().contains("named-desc-clicked"))
            assertTrue(replay(true).completed)
            assertTrue(tree().contains("named-desc-clicked"))
        } finally { adb.disconnect() }
    }

    @Test fun accessibilityDistinguishesEmptyDescriptionFromNull() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEmptyIdAccessibility") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        verifyDescription(PhoneAutomationSkill(context), true)
    }

    @Test fun adbTreatsEmptyDescriptionAndNullAsAmbiguous() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEmptyIdAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port); assertTrue(adb.isLocalConnected)
            verifyDescription(PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context)), false)
        } finally { adb.disconnect() }
    }

    private suspend fun verifyDescription(skill: PhoneAutomationSkill, expectedSuccess: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_empty_desc_null_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
        withTimeout(10_000) { while (!tree().contains("empty-desc-null-target")) delay(100) }
        val source = """{"caseName":"empty-description","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-desc-null-target","description":""}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        val step = conversion.cases.single().steps.single()
        val result = skill.execute(ToolCall("click", step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
        val success = !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
        assertEquals(result.content, expectedSuccess, success)
        val after = tree()
        assertEquals(expectedSuccess, after.contains("empty-desc-null-clicked"))
        assertFalse(after.contains("null-desc-clicked"))
    }

    @Test fun accessibilityDistinguishesEmptyFromNull() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEmptyIdAccessibility") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        verify(PhoneAutomationSkill(context), true)
    }

    @Test fun adbTreatsEmptyAndNullAsAmbiguous() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEmptyIdAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port); assertTrue(adb.isLocalConnected)
            verify(PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context)), false)
        } finally { adb.disconnect() }
    }

    private suspend fun verify(skill: PhoneAutomationSkill, expectedSuccess: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_empty_id_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content
        withTimeout(10_000) { while (!tree().contains("empty-id-target")) delay(100) }
        val source = """{"caseName":"empty-id","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"empty-id-target","resourceId":""}}]}}"""
        val conversion = SoloPiCaseConverter.convert(source)
        assertTrue(conversion.error, conversion.isSuccess)
        val current = conversion.cases.single().steps.single()
        val old = current.copy(arguments = current.arguments - "resource_id")
        val log = JsonParser.parseString(source).asJsonObject.getAsJsonObject("operationLog").toString()
        val stored = TestCaseEntity(name = "empty-id", intent = "", stepsJson = Gson().toJson(listOf(old)), legacyOperationLog = log)
        val step = LegacyActionReplayUpgrade.apply(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)), listOf(old)).single()
        assertTrue("The old step must recover its explicit empty resource ID", step.arguments.containsKey("resource_id"))
        val result = skill.execute(ToolCall("click", step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
        val success = !result.isError && runCatching { JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean }.getOrDefault(false)
        assertEquals(result.content, expectedSuccess, success)
        val after = tree()
        assertEquals(expectedSuccess, after.contains("empty-id-clicked"))
        assertFalse(after.contains("null-id-clicked"))
    }
}
