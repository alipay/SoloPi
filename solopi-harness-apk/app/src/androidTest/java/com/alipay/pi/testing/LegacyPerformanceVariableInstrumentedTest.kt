package com.alipay.pi.testing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.skill.ToolCall
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyPerformanceVariableInstrumentedTest {
    @Test fun restoredHistoricalCaseRunsThroughEngine() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePerformanceVariable") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val dependencies = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val database = dependencies.database()
        assertNull(database.performanceSessionDao().getRunning())
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(
            android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
        )
        for (command in listOf("settings delete secure enabled_accessibility_services",
            "settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService",
            "settings put secure accessibility_enabled 1")) {
            automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() } }
        }
        kotlinx.coroutines.withTimeout(20_000) {
            while (!com.alipay.pi.service.accessibility.AccessibilityCoreService.isRunning()) kotlinx.coroutines.delay(100)
        }
        val target = "com.alipay.pi.test"
        val log = """{"steps":[{"stepId":"start","operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecord","checkList":"CPU,Memory"}}}]}"""
        val source = JsonObject().apply {
            addProperty("caseName", "historical performance"); addProperty("caseDesc", "")
            addProperty("targetAppPackage", target); addProperty("operationLog", log)
        }
        val converted = SoloPiCaseConverter.convert(listOf(source))
        assertTrue(converted.error, converted.isSuccess)
        val old = converted.cases.single().steps.map { it.copy(arguments = it.arguments - "sampling_policy") }
        val raw = com.alipay.pi.data.db.TestCaseEntity(name = "historical performance", intent = "",
            targetPackage = target, stepsJson = Gson().toJson(old), legacyOperationLog = log)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        database.testCaseDao().upsert(saved)
        var runId: String? = null
        try {
            app.startActivity(android.content.Intent().setClassName(target, "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
            kotlinx.coroutines.withTimeout(10_000) {
                while (true) {
                    val root = com.alipay.pi.service.accessibility.AccessibilityCoreService.instance?.getActiveWindowRoot()
                    val ready = try { root?.packageName?.toString() == target } finally { root?.recycle() }
                    if (ready) break
                    kotlinx.coroutines.delay(100)
                }
            }
            runId = dependencies.engine().runSingleCase(saved.id, includePostProcessing = false, options = ReplayOptions(restartApp = false))
            val report = dependencies.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(report.errorMsg, com.alipay.pi.data.model.TestStatus.PASSED, report.status)
            val session = requireNotNull(database.performanceSessionDao().getRunning())
            assertEquals("legacy_per_metric", session.workflowMode)
            kotlinx.coroutines.delay(2_200)
            assertEquals(setOf("CPU", "Memory"), database.performanceSampleDao().getBySession(session.id).mapNotNull { it.metricKey }.toSet())
        } finally {
            database.performanceSessionDao().getRunning()?.takeIf { it.targetPackage == target }?.let { session ->
                val skill = requireNotNull(dependencies.registry().getSkillById("builtin_performance"))
                val result = skill.execute(ToolCall("stop", "stop_performance_session", JsonObject().apply { addProperty("session_id", session.id) }))
                assertFalse(result.content, result.isError)
                database.performanceSessionDao().delete(session.id)
            }
            runId?.let { dependencies.tests().deleteRun(it) }
            database.testCaseDao().delete(saved.id)
        }
    }

    @Test fun resolvesMetricsBeforeStartingRealSession() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePerformanceVariable") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val skill = requireNotNull(EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("builtin_performance"))
        val gson = Gson()
        val source = """{"caseName":"dynamic-metrics","targetAppPackage":"com.alipay.pi.test","operationLog":{"steps":[{"stepId":"start","operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecord","checkList":"${'$'}{metric},記憶體"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        var sessionId: String? = null
        suspend fun run(value: String?): Boolean {
            val variables = value?.let { mapOf("metric" to it) } ?: emptyMap()
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, gson.toJsonTree(step.arguments).asJsonObject))
                    if (result.isError) return false
                    val data = JsonParser.parseString(result.content).asJsonObject
                    val session = data.getAsJsonObject("session")
                    sessionId = session.get("id").asString
                    assertEquals(setOf("CPU", "Memory"), session.get("selectedItems").asString.split(',').toSet())
                    assertEquals("legacy_per_metric", session.get("workflowMode").asString)
                    return data.get("success").asBoolean
                }
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            return ReplayRuntimeInterpreter(converted.cases.single().steps, variables).run(hooks).completed
        }
        try {
            assertFalse(run(null))
            assertFalse(run(""))
            assertFalse(run("unknown"))
            assertTrue(run("cpu"))
            assertNotNull(sessionId)
            kotlinx.coroutines.delay(2_200)
            val database = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).database()
            val keys = database.performanceSampleDao().getBySession(requireNotNull(sessionId)).mapNotNull { it.metricKey }.toSet()
            assertEquals(setOf("CPU", "Memory"), keys)
        } finally {
            sessionId?.let { id ->
                val result = skill.execute(ToolCall("stop", "stop_performance_session", JsonObject().apply { addProperty("session_id", id) }))
                assertFalse(result.content, result.isError)
            }
        }
    }
}
