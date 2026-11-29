package com.alipay.pi.testing

import android.content.Intent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyHideKeyboardInstrumentedTest {
    @Test fun oldKeyboardActionExportsVerifiedSnapshotWithoutChangingStoredCase() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val source = """{"caseName":"hide-export","operationLog":{"steps":[{"stepId":"hide","operationMethod":{"actionEnum":"HIDE_INPUT_METHOD","encrypt":false}}]}}"""
        val imported = deps.tests().importCases(source).single()
        var roundTrip: String? = null
        try {
            val saved = requireNotNull(deps.tests().getCase(imported))
            val oldStep = deps.tests().decodeSteps(saved.stepsJson).single().copy(toolName = "phone_hide_keyboard", arguments = emptyMap())
            val raw = saved.copy(stepsJson = Gson().toJson(listOf(oldStep)))
            val old = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
            deps.database().testCaseDao().upsert(old)
            val exported = requireNotNull(deps.tests().exportCase(imported))
            val document = JsonParser.parseString(exported).asJsonObject
            assertTrue(document.has("legacySource"))
            assertEquals("phone_hide_keyboard_if_visible", document.getAsJsonArray("steps")[0].asJsonObject.get("toolName").asString)
            assertEquals(old.stepsJson, deps.tests().getCase(imported)?.stepsJson)
            roundTrip = deps.tests().importCases(exported).single()
            assertEquals(old.legacyOperationLog, deps.tests().getCase(requireNotNull(roundTrip))?.legacyOperationLog)
            deps.database().testCaseDao().upsert(old.copy(name = "edited"))
            val edited = JsonParser.parseString(deps.tests().exportCase(imported)).asJsonObject
            assertFalse(edited.has("legacySource"))
            assertEquals("phone_hide_keyboard", edited.getAsJsonArray("steps")[0].asJsonObject.get("toolName").asString)
        } finally {
            roundTrip?.let { deps.tests().deleteCase(it) }
            deps.tests().deleteCase(imported)
        }
    }

    @Test fun convertedHideDismissesOnlyVisibleKeyboardWithoutAdb() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableHideKeyboard") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_unicode_input_fixture", false).putExtra("keep_input_unfocused", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val skill = PhoneAutomationSkill(context)
        suspend fun visible(): Boolean {
            val windows = AccessibilityCoreService.instance?.windows.orEmpty()
            return try { windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
            finally { windows.forEach { it.recycle() } }
        }
        val source = """{"caseName":"hide","operationLog":{"steps":[{"stepId":"hide","operationMethod":{"actionEnum":"HIDE_INPUT_METHOD","encrypt":false}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val step = converted.cases.single().steps.single()
        suspend fun hide() = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
        withTimeout(10_000) {
            while (!skill.execute(ToolCall("tree", "phone_get_ui_tree", JsonObject())).content.contains("legacy-unicode-field")) delay(100)
        }
        val noKeyboard = hide()
        assertTrue(noKeyboard.content, !noKeyboard.isError && JsonParser.parseString(noKeyboard.content).asJsonObject.get("success").asBoolean)
        val click = skill.execute(ToolCall("focus", "phone_click_element", JsonObject().apply { addProperty("desc", "legacy-unicode-field") }))
        assertTrue(click.content, !click.isError && JsonParser.parseString(click.content).asJsonObject.get("success").asBoolean)
        withTimeout(10_000) { while (!visible()) delay(100) }
        val hidden = hide()
        assertTrue(hidden.content, !hidden.isError && JsonParser.parseString(hidden.content).asJsonObject.get("success").asBoolean)
        assertFalse(visible())

        val app = context.applicationContext as com.alipay.pi.QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        app.adbManager.disconnect()
        val legacyLog = JsonParser.parseString(source).asJsonObject.get("operationLog").toString()
        val original = step.copy(toolName = "phone_hide_keyboard", arguments = emptyMap())
        val raw = TestCaseEntity(name = "hide", intent = "", targetPackage = "com.alipay.pi.test",
            stepsJson = Gson().toJson(listOf(original)), legacyOperationLog = legacyLog)
        val saved = raw.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(raw))
        var runId: String? = null
        try {
            deps.database().testCaseDao().insertNew(saved)
            val reopen = skill.execute(ToolCall("focus-again", "phone_click_element", JsonObject().apply { addProperty("desc", "legacy-unicode-field") }))
            assertTrue(reopen.content, !reopen.isError && JsonParser.parseString(reopen.content).asJsonObject.get("success").asBoolean)
            withTimeout(10_000) { while (!visible()) delay(100) }
            runId = withTimeout(60_000) { deps.engine().runSingleCase(saved.id, includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            val report = deps.tests().getReportsByRun(requireNotNull(runId)).single()
            assertEquals(TestStatus.PASSED, report.status)
            assertEquals("phone_hide_keyboard_if_visible", deps.tests().decodeResults(report.stepsResultJson).single().toolName)
            assertFalse(visible())
            assertEquals(saved.stepsJson, deps.tests().getCase(saved.id)?.stepsJson)
        } finally {
            runId?.let { deps.tests().deleteRun(it) }
            deps.tests().deleteCase(saved.id)
            app.adbManager.disconnect()
        }
    }
}
