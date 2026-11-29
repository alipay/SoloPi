package com.alipay.pi.testing

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.skill.ToolCall
import com.google.gson.Gson
import com.google.gson.JsonParser
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacySearchGuardInstrumentedTest {
    @Test fun guardedNodeReadRejectsPasswordAfterNodeChanges() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("safeNodeRead") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val skill = requireNotNull(EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = automation.executeShellCommand(command).use { fd -> java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() } }
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
        shell("settings put secure accessibility_enabled 1")
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        suspend fun show(password: Boolean) {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_unicode_input_fixture", password).putExtra("keep_input_unfocused", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) {
                while (true) {
                    val root = AccessibilityCoreService.instance?.rootInActiveWindow
                    val nodes = root?.findAccessibilityNodeInfosByText("legacy-unicode-field").orEmpty()
                    val found = nodes.any { it.isPassword == password }
                    nodes.forEach { it.recycle() }; root?.recycle()
                    if (found) break
                    delay(100)
                }
            }
        }
        suspend fun read() = skill.execute(ToolCall("safe-read", "phone_get_element", com.google.gson.JsonObject().apply {
            addProperty("desc", "legacy-unicode-field")
            addProperty("legacy_node", true)
            addProperty("require_non_sensitive", true)
        }))
        show(false)
        val normal = read()
        assertFalse(normal.content, normal.isError)
        assertEquals("before", JsonParser.parseString(normal.content).asJsonObject.getAsJsonObject("node").get("text").asString)
        val selected = RecordingNodeSelectionPolicy.Selection(
            RecordingNodeSelectionPolicy.Node(RecordingNodeSelectionPolicy.Bounds(0, 0, 1, 1), null,
                "before", "legacy-unicode-field", true, true, false),
            mapOf("desc" to "legacy-unicode-field", "legacy_node" to true))
        val assertion = requireNotNull(RecordingAssertionStepFactory.create(selected, "text", "assert_accurate", "before"))
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: com.alipay.pi.data.model.TestStep) = false
            override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean,
                error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? {
                val result = skill.execute(ToolCall("assert-read", "phone_get_element", Gson().toJsonTree(locator).asJsonObject))
                if (result.isError) return null
                return JsonParser.parseString(result.content).asJsonObject.getAsJsonObject("node")
                    .entrySet().associate { (key, value) -> key to value.asString }
            }
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        assertTrue(ReplayRuntimeInterpreter(listOf(assertion)).run(hooks).completed)
        show(true)
        assertTrue(read().isError)
        assertFalse(ReplayRuntimeInterpreter(listOf(assertion)).run(hooks).completed)
    }
    @Test fun searchReplayWithoutLocalAdbReportsRequirement() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSearchNoAdb") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = automation.executeShellCommand(command).use { fd -> java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() } }
        fun hasText(text: String): Boolean {
            val root = AccessibilityCoreService.instance?.rootInActiveWindow ?: return false
            return try { root.findAccessibilityNodeInfosByText(text).let { nodes ->
                val found = nodes.isNotEmpty(); nodes.forEach { it.recycle() }; found
            } } finally { root.recycle() }
        }
        var caseId: String? = null
        var runId: String? = null
        try {
            app.adbManager.disconnect()
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            shell("settings put secure accessibility_enabled 1")
            withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_unicode_input_fixture", false)
                .putExtra("legacy_editor_action", android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!hasText("editor-action:none")) delay(100) }
            val source = """{"caseName":"search replay","operationLog":{"steps":[{"stepId":"search","operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"query"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","description":"legacy-unicode-field"}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            caseId = deps.tests().saveCase("search no adb fixture", "", converted.cases.single().steps, "com.alipay.pi.test")
            runId = withTimeout(60_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            assertNotEquals(com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            val results = deps.tests().decodeResults(report.stepsResultJson)
            val search = results.single()
            assertEquals(app.getString(com.alipay.pi.R.string.record_search_local_adb_required), search.error)
            assertTrue(hasText("before"))
            assertFalse(hasText("query"))
            assertTrue(hasText("editor-action:none"))
        } finally {
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            app.adbManager.disconnect()
        }
    }
    @Test fun legacySearchExplainsMissingLocalAdb() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSearchNoAdb") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as com.alipay.pi.QwenPawApplication
        val skill = requireNotNull(EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        try {
            app.adbManager.disconnect()
            val result = skill.execute(ToolCall("search", "phone_press_enter", com.google.gson.JsonObject().apply {
                addProperty("legacy_editor_text", "query")
            }))
            val response = JsonParser.parseString(result.content).asJsonObject
            assertFalse(response.get("success").asBoolean)
            assertFalse(response.get("retryable").asBoolean)
            assertEquals(app.getString(com.alipay.pi.R.string.record_search_local_adb_required), response.get("message").asString)
        } finally { app.adbManager.disconnect() }
    }
    @Test fun legacyWaitRejectsNonLocalAdbBeforeReadingOrScrolling() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableAdbWait") == "1")
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val skill = requireNotNull(EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        assertFalse(AccessibilityCoreService.isRunning())
        try {
            withTimeout(20_000) { while (!app.adbManager.isConnected) {
                app.adbManager.connect("localhost.", port); if (!app.adbManager.isConnected) delay(250)
            } }
            assertFalse(app.adbManager.isLocalConnected)
            val result = skill.execute(ToolCall("wait", "phone_reveal_and_wait_for_element", com.google.gson.JsonObject().apply {
                addProperty("desc", "target"); addProperty("legacy_node", true); addProperty("legacy_timeout_ms", 500)
            }))
            assertTrue(result.content, result.isError)
            assertEquals("Legacy element wait requires a stable local ADB connection", result.content)
        } finally { app.adbManager.disconnect() }
    }
    @Test fun adbLegacyWaitFindsVisibleTargetAndTimesOutForMissingTarget() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableAdbWait") == "1")
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val skill = requireNotNull(EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        assertFalse(AccessibilityCoreService.isRunning())
        try {
            withTimeout(20_000) { while (!app.adbManager.isLocalConnected) {
                app.adbManager.connect("127.0.0.1", port); if (!app.adbManager.isLocalConnected) delay(250)
            } }
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val fallback = com.alipay.pi.service.adb.AdbFallbackExecutor(app.adbManager, context)
            withTimeout(10_000) { while (!fallback.getUiTree().contains("multi-click-fixture")) delay(100) }
            suspend fun waitFor(desc: String) = skill.execute(ToolCall("wait", "phone_reveal_and_wait_for_element", com.google.gson.JsonObject().apply {
                addProperty("desc", desc); addProperty("legacy_node", true); addProperty("legacy_timeout_ms", 500)
            }))
            val found = waitFor("multi-click-fixture")
            assertTrue(found.content, JsonParser.parseString(found.content).asJsonObject.get("success").asBoolean)
            val missing = waitFor("not-present-fixture")
            assertFalse(missing.content, JsonParser.parseString(missing.content).asJsonObject.get("success").asBoolean)
        } finally { app.adbManager.disconnect() }
    }
    @Test fun emptyLegacyNodeInputFailsBeforeSearch() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val skill = requireNotNull(EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        val result = skill.execute(ToolCall("input", "phone_legacy_input_node", com.google.gson.JsonObject().apply {
            addProperty("input_text", ""); addProperty("desc", "missing target")
        }))
        assertTrue(result.content, result.isError)
        assertEquals("Legacy node input requires non-empty text", result.content)
    }
    @Test fun emptyGlobalVariableKeepsFocusedFieldUnchanged() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSearchGuard") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_unicode_input_fixture", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        suspend fun field(): Pair<String?, Boolean>? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return@withContext null
            try {
                val nodes = root.findAccessibilityNodeInfosByText("before")
                try { nodes.firstOrNull { it.contentDescription?.toString() == "legacy-unicode-field" }?.let { it.text?.toString() to it.isFocused } }
                finally { @Suppress("DEPRECATION") nodes.forEach { it.recycle() } }
            } finally { @Suppress("DEPRECATION") root.recycle() }
        }
        withTimeout(15_000) { while (field()?.first != "before") delay(100) }
        val root = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow)
        val nodes = root.findAccessibilityNodeInfosByText("before")
        try {
            assertTrue(nodes.single { it.contentDescription?.toString() == "legacy-unicode-field" }
                .performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS))
        } finally { @Suppress("DEPRECATION") nodes.forEach { it.recycle() }; @Suppress("DEPRECATION") root.recycle() }
        withTimeout(5_000) { while (field() != ("before" to true)) delay(100) }
        val converted = SoloPiCaseConverter.convert("""{"caseName":"global","operationLog":{"steps":[{"stepId":"global","operationMethod":{"actionEnum":"INPUT_GLOBAL","encrypt":false,"operationParam":{"text":"${'$'}{value}"}}}]}}""")
        assertTrue(converted.error, converted.isSuccess)
        val skill = requireNotNull(EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        var error: String? = null
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                error = result.content
                return !result.isError
            }
            override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        assertFalse(ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("value" to "")).run(hooks).completed)
        assertEquals("Legacy global input requires non-empty text", error)
        assertEquals("before" to true, field())
    }
    @Test fun emptyLegacyGlobalInputFailsBeforeAccessingFocus() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
        val skill = requireNotNull(deps.registry().getSkillById("builtin_phone_automation"))
        val step = SoloPiCaseConverter.convert(listOf(com.google.gson.JsonObject().apply {
            addProperty("caseName", "empty global input")
            addProperty("operationLog", """{"steps":[{"operationMethod":{"actionEnum":"INPUT_GLOBAL","encrypt":false,"operationParam":{"text":""}}}]}""")
        })).cases.single().steps.single()
        val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
        assertTrue(result.content, result.isError)
        assertEquals("Legacy global input requires non-empty text", result.content)
    }
    @Test fun recordedStableFallbackWorksWithLocalAdbAndRejectsAmbiguity() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableRecordedFallback") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        assertFalse(AccessibilityCoreService.isRunning())
        try {
            withTimeout(20_000) { while (!app.adbManager.isLocalConnected) { app.adbManager.connect("127.0.0.1", port); if (!app.adbManager.isLocalConnected) delay(250) } }
            val fallback = com.alipay.pi.service.adb.AdbFallbackExecutor(app.adbManager, context)
            val skill = requireNotNull(deps.registry().getSkillById("builtin_phone_automation"))
            suspend fun click(text: String, desc: String) = skill.execute(ToolCall("fixture", "phone_click_element", com.google.gson.JsonObject().apply {
                addProperty("text", text); addProperty("desc", desc); addProperty("exact_text", true); addProperty("recorded_stable_fallback", true)
            }))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!fallback.getUiTree().contains("multi-click-fixture")) delay(100) }
            val found = click("changed text", "multi-click-fixture")
            assertFalse(found.content, found.isError)
            assertTrue(found.content, JsonParser.parseString(found.content).asJsonObject.get("success").asBoolean)
            assertTrue(fallback.getUiTree().contains("Clicked item 1: 1"))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("recorded_fallback_ambiguous", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!fallback.getUiTree().contains("First target")) delay(100) }
            val ambiguous = click("changed text", "shared recorded target")
            assertEquals("ambiguous_element", JsonParser.parseString(ambiguous.content).asJsonObject.get("code").asString)
            val tree = fallback.getUiTree()
            assertTrue(tree.contains("First target") && tree.contains("Second target"))
            assertFalse(tree.contains("clicked First target") || tree.contains("clicked Second target"))
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("recorded_fallback_ambiguous", true).putExtra("recorded_fallback_similar", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!fallback.getUiTree().contains("shared recorded target extra")) delay(100) }
            val exactDescription = click("changed text", "shared recorded target")
            assertTrue(exactDescription.content, JsonParser.parseString(exactDescription.content).asJsonObject.get("success").asBoolean)
            val exactTree = fallback.getUiTree()
            assertTrue(exactTree.contains("clicked First target"))
            assertTrue(exactTree.contains("Second target"))
        } finally { app.adbManager.disconnect() }
    }
    @Test fun duplicateIdsRestoreLegacyKeyboardDuringRealReplay() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableDuplicateUpgrade") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        assertFalse(AccessibilityCoreService.isRunning())
        var caseId: String? = null
        var runId: String? = null
        try {
            withTimeout(20_000) { while (!app.adbManager.isLocalConnected) { app.adbManager.connect("127.0.0.1", port); if (!app.adbManager.isLocalConnected) delay(250) } }
            val fallback = com.alipay.pi.service.adb.AdbFallbackExecutor(app.adbManager, context)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!fallback.getUiTree().contains("Result:")) delay(100) }
            val log = """{"steps":[{"stepId":"same","operationMethod":{"actionEnum":"KEYBOARD_INPUT","encrypt":false,"operationParam":{"text":"a1b"}}},{"stepId":"same","operationMethod":{"actionEnum":"SLEEP","encrypt":false,"operationParam":{"text":"100"}}}]}"""
            val source = com.google.gson.JsonObject().apply { addProperty("caseName", "duplicate upgrade"); addProperty("operationLog", log) }
            val converted = SoloPiCaseConverter.convert(listOf(source))
            assertTrue(converted.error, converted.isSuccess)
            val old = converted.cases.single().steps.map { it.copy(arguments = it.arguments - "legacy_keyboard") }
            caseId = deps.tests().saveCase("duplicate upgrade", "", old, "com.alipay.pi.test")
            val dao = deps.database().testCaseDao()
            val stored = requireNotNull(dao.getById(requireNotNull(caseId))).copy(legacyOperationLog = log)
            dao.upsert(stored.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(stored)))
            runId = withTimeout(60_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            assertTrue(fallback.getUiTree().contains("Result: a1b"))
            assertFalse(deps.tests().decodeSteps(requireNotNull(dao.getById(requireNotNull(caseId))).stepsJson).first().arguments.containsKey("legacy_keyboard"))
        } finally {
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            app.adbManager.disconnect()
        }
    }
    @Test fun duplicateStepIdsKeepEachReplayEvidence() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableEvidenceReplay") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = app.adbManager
        var caseId: String? = null
        var runId: String? = null
        try {
            withTimeout(20_000) { while (!adb.isLocalConnected) { adb.connect("127.0.0.1", port); if (!adb.isLocalConnected) delay(250) } }
            val fallback = com.alipay.pi.service.adb.AdbFallbackExecutor(adb, context)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_keyboard_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!fallback.getUiTree().contains("Result:")) delay(100) }
            val source = """{"caseName":"duplicate evidence","operationLog":{"steps":[{"stepId":"same","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"b"}},{"stepId":"same","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"b"}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            caseId = deps.tests().saveCase("duplicate evidence fixture", "", converted.cases.single().steps, "com.alipay.pi.test")
            runId = withTimeout(60_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            val results = deps.tests().decodeResults(report.stepsResultJson)
            assertEquals(listOf("same", "same"), results.map { it.stepId })
            val screenshots = results.map { java.io.File(requireNotNull(it.screenshotPath)) }
            val trees = results.map { java.io.File(requireNotNull(it.uiTreePath)) }
            assertEquals(2, screenshots.map { it.path }.distinct().size)
            assertEquals(2, trees.map { it.path }.distinct().size)
            assertTrue(screenshots.all { it.isFile && it.length() > 0 })
            assertTrue(trees[0].readText().contains("Result: b"))
            assertFalse(trees[0].readText().contains("Result: bb"))
            assertTrue(trees[1].readText().contains("Result: bb"))
            val exported = requireNotNull(com.alipay.pi.cli.HarnessEvidenceExporter(context, deps.tests(), Gson()).exportRun(requireNotNull(runId)))
            val archive = java.io.File(context.cacheDir, exported.relativePath)
            try {
                java.util.zip.ZipFile(archive).use { zip ->
                    val manifest = JsonParser.parseReader(zip.getInputStream(zip.getEntry("manifest.json")).reader()).asJsonObject
                    val entries = manifest.getAsJsonArray("files").map { it.asJsonObject }
                        .filter { it.get("reportId")?.asString == report.id && it.get("kind")?.asString == "screenshot" }
                    assertEquals(setOf(0, 1), entries.map { it.get("stepIndex").asInt }.toSet())
                    assertEquals(2, entries.map { it.get("path").asString }.distinct().size)
                }
            } finally { archive.delete() }
        } finally {
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            adb.disconnect()
        }
    }
    @Test fun legacySearchCaseUsesEditorActionThroughReplayEngine() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableSearchReplay") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val useAccessibility = args.getString("searchReplayAccessibility") == "1"
        if (!useAccessibility) assertFalse(AccessibilityCoreService.isRunning())
        val adb = app.adbManager
        var caseId: String? = null
        var runId: String? = null
        try {
            withTimeout(20_000) {
                while (!adb.isLocalConnected) { adb.connect("127.0.0.1", port); if (!adb.isLocalConnected) delay(250) }
            }
            assertTrue(adb.isLocalConnected)
            suspend fun shell(command: String) = (adb.executeShell(command) as com.alipay.pi.service.adb.AdbResult.Success).output.trim()
            if (useAccessibility) {
                shell("settings delete secure enabled_accessibility_services")
                shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
                shell("settings put secure accessibility_enabled 1")
                withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            }
            val originalIme = shell("settings get secure default_input_method")
            val enabledImes = shell("ime list -s").lines().sorted()
            val fallback = com.alipay.pi.service.adb.AdbFallbackExecutor(adb, context)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_unicode_input_fixture", false)
                .putExtra("legacy_editor_action", android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            fun accessibilityHas(text: String): Boolean {
                val root = AccessibilityCoreService.instance?.rootInActiveWindow ?: return false
                return try { root.findAccessibilityNodeInfosByText(text).let { nodes ->
                    val found = nodes.isNotEmpty(); nodes.forEach { it.recycle() }; found
                } } finally { root.recycle() }
            }
            withTimeout(10_000) { while (if (useAccessibility) !accessibilityHas("editor-action:none") else !fallback.getUiTree().contains("editor-action:none")) delay(100) }
            val source = """{"caseName":"search replay","operationLog":{"steps":[{"stepId":"search","operationMethod":{"actionEnum":"INPUT_SEARCH","encrypt":false,"operationParam":{"text":"query"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","description":"legacy-unicode-field"}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            caseId = deps.tests().saveCase("search replay fixture", "", converted.cases.single().steps, "com.alipay.pi.test")
            runId = withTimeout(60_000) { deps.engine().runSingleCase(requireNotNull(caseId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            if (useAccessibility && report.status != com.alipay.pi.data.model.TestStatus.PASSED) {
                val root = AccessibilityCoreService.instance?.rootInActiveWindow
                try {
                    val nodes = root?.findAccessibilityNodeInfosByText("query").orEmpty()
                    android.util.Log.i("SearchReplayFixture", "adb=${adb.isLocalConnected} matching=${nodes.size} focused=${nodes.count { it.isFocused }}")
                    nodes.forEach { it.recycle() }
                } finally { root?.recycle() }
            }
            assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            if (useAccessibility) {
                assertTrue(accessibilityHas("query"))
                assertTrue(accessibilityHas("editor-action:${android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH}"))
            } else {
                val tree = fallback.getUiTree()
                assertTrue(tree, tree.contains("query"))
                assertTrue(tree, tree.contains("editor-action:${android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH}"))
            }
            assertEquals(originalIme, shell("settings get secure default_input_method"))
            assertEquals(enabledImes, shell("ime list -s").lines().sorted())
        } finally {
            runId?.let { deps.tests().deleteRun(it) }
            caseId?.let { deps.tests().deleteCase(it) }
            adb.disconnect()
        }
    }
    @Test fun emptyClickInputRunsThroughSavedCaseAndReport() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSearchGuard") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
        val source = instrumentation.context.assets.open("legacy-empty-input-case.json").bufferedReader().use { it.readText() }
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val caseId = deps.tests().saveCase("empty input engine fixture", "", converted.cases.single().steps, "com.alipay.pi.test")
        var runId: String? = null
        try {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_unicode_input_fixture", false).putExtra("keep_input_unfocused", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) {
                while (AccessibilityCoreService.instance?.rootInActiveWindow?.let { root ->
                    try { root.packageName?.toString() != "com.alipay.pi.test" } finally { @Suppress("DEPRECATION") root.recycle() }
                } != false) delay(100)
            }
            runId = withTimeout(60_000) { deps.engine().runSingleCase(caseId, includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            assertTrue(report.totalSteps > 0)
            val root = requireNotNull(AccessibilityCoreService.instance?.rootInActiveWindow)
            try {
                val matches = root.findAccessibilityNodeInfosByText("before")
                try {
                    val input = matches.single { it.contentDescription?.toString() == "legacy-unicode-field" }
                    assertEquals("before", input.text?.toString())
                    assertFalse(input.isFocused)
                } finally { @Suppress("DEPRECATION") matches.forEach { it.recycle() } }
            } finally { @Suppress("DEPRECATION") root.recycle() }
        } finally {
            runId?.let { deps.tests().deleteRun(it) }
            deps.tests().deleteCase(caseId)
        }
    }
    @Test fun emptyClickInputDoesNotChangeExistingText() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSearchGuard") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_unicode_input_fixture", false).putExtra("keep_input_unfocused", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        delay(1_000)
        val skill = requireNotNull(EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        val source = """{"caseName":"empty","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"CLICK_AND_INPUT","encrypt":false,"operationParam":{"text":"${'$'}{value}"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","description":"legacy-unicode-field"}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val calls = mutableListOf<String>()
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                calls.add(step.toolName)
                val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
            }
            override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String) = emptyMap<String, String>()
        }
        suspend fun assertInputUnchangedAndUnfocused() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            val root = requireNotNull(AccessibilityCoreService.instance?.rootInActiveWindow)
            try {
                val matches = root.findAccessibilityNodeInfosByText("before")
                try {
                    val input = matches.single { it.contentDescription?.toString() == "legacy-unicode-field" }
                    assertEquals("before", input.text?.toString())
                    assertFalse("Empty input must not focus the field", input.isFocused)
                } finally { @Suppress("DEPRECATION") matches.forEach { it.recycle() } }
            } finally { @Suppress("DEPRECATION") root.recycle() }
        }
        assertInputUnchangedAndUnfocused()
        assertTrue(withTimeout(60_000) { ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("value" to "")).run(hooks) }.completed)
        assertEquals(listOf("phone_get_element"), calls)
        assertInputUnchangedAndUnfocused()
        val tree = skill.execute(ToolCall("tree", "phone_get_ui_tree", com.google.gson.JsonObject()))
        assertTrue(tree.content, tree.content.contains("before"))
    }

    @Test fun accessibilitySearchRevealsOffscreenInputAndFocus() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSearchGuard") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val skill = requireNotNull(EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        for (action in listOf("FOCUS", "INPUT")) {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_search_input_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            delay(1_000)
            val source = """{"caseName":"input","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"$action","encrypt":false,"operationParam":{"text":"search-value"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","description":"legacy-scroll-input"}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            val step = converted.cases.single().steps.single()
            val result = withTimeout(60_000) { skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject)) }
            assertFalse("$action: ${result.content}", result.isError)
            assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            if (action == "INPUT") {
                val tree = skill.execute(ToolCall("tree", "phone_get_ui_tree", com.google.gson.JsonObject()))
                assertTrue(tree.content, tree.content.contains("search-value"))
            }
        }
    }
    @Test fun accessibilitySearchUsesScrollableViewport() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableSearchGuard") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_search_scroll_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        delay(1_000)
        val skill = requireNotNull(EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_phone_automation"))
        val source = """{"caseName":"search","operationLog":{"steps":[{"stepId":"click","operationMethod":{"actionEnum":"CLICK","encrypt":false},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"Scroll item 15"}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val step = converted.cases.single().steps.single()
        val result = withTimeout(60_000) { skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject)) }
        assertFalse(result.content, result.isError)
        assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
        val tree = skill.execute(ToolCall("tree", "phone_get_ui_tree", com.google.gson.JsonObject()))
        assertTrue(tree.content, tree.content.contains("legacy-scroll-target-clicked"))
    }
}
