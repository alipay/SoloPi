package com.alipay.pi.testing

import android.content.Intent
import android.os.Bundle
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.UiLocator
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbResult
import com.alipay.pi.service.adb.LegacyImeLease
import com.alipay.pi.service.adb.LegacyImeRecovery
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyUnicodeInputInstrumentedTest {
    @Test fun legacyEditorActionsDispatchOnceAndRestoreIme() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableUnicodeInput") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            suspend fun shell(command: String) = (adb.executeShell(command) as AdbResult.Success).output.trim()
            val original = shell("settings get secure default_input_method")
            val enabled = shell("ime list -s").lines().sorted()
            val fallback = AdbFallbackExecutor(adb, context)
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
            val target = UiLocator.NodeQuery(description = "legacy-unicode-field", className = "android.widget.EditText",
                currentScreenSize = metrics.widthPixels to metrics.heightPixels)
            val modes = listOf(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH,
                android.view.inputmethod.EditorInfo.IME_ACTION_GO, android.view.inputmethod.EditorInfo.IME_ACTION_SEND,
                android.view.inputmethod.EditorInfo.IME_ACTION_NONE)
            for (mode in modes) {
                context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .putExtra("legacy_unicode_input_fixture", false).putExtra("legacy_editor_action", mode)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                withTimeout(10_000) { while (!fallback.getUiTree().contains("editor-action:none")) delay(100) }
                assertEquals(AdbFallbackExecutor.LegacyTextResult.VERIFIED, fallback.replaceLegacyFocusedText("query", target))
                assertEquals(AdbFallbackExecutor.LegacyTextResult.UNAVAILABLE, fallback.submitLegacyEditorAction("different"))
                assertEquals(AdbFallbackExecutor.LegacyTextResult.UNAVAILABLE, fallback.submitLegacyEditorAction("query", validateTarget = { false }))
                assertTrue(fallback.getUiTree().contains("editor-action:none"))
                val action = PhoneAutomationSkill(context, fallback).execute(ToolCall("editor", "phone_press_enter",
                    com.google.gson.JsonObject().apply { addProperty("legacy_editor_text", "query") }))
                assertFalse(action.content, action.isError)
                assertTrue(action.content, JsonParser.parseString(action.content).asJsonObject.get("success").asBoolean)
                val expected = if (mode == android.view.inputmethod.EditorInfo.IME_ACTION_NONE) "editor-key:enter" else "editor-action:$mode"
                withTimeout(10_000) { while (!fallback.getUiTree().contains(expected)) delay(100) }
                assertEquals(original, shell("settings get secure default_input_method"))
                assertEquals(enabled, shell("ime list -s").lines().sorted())
            }
        } finally { adb.disconnect() }
    }
    @Test fun holdImeLeaseForRebootRecoveryTest() { runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableImeReboot") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            adb.withStableConnection(localOnly = true) {
                val previous = requireNotNull(LegacyImeRecovery.begin(context))
                val lease = LegacyImeLease.open(adb, context.packageName, previous)
                try {
                    assertTrue(lease.start())
                    InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("imeLease", "READY") })
                    delay(60_000)
                } finally { lease.close(); LegacyImeRecovery.finish(context, false) }
            }
        } finally { adb.disconnect() }
    } }

    @Test fun unicodeInputAndImeLeaseRestore() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableUnicodeInput") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            suspend fun shell(command: String): String = (adb.executeShell(command) as AdbResult.Success).output.trim()
            val originalIme = shell("settings get secure default_input_method")
            val originalEnabled = shell("ime list -s").lines().sorted()
            val fallback = AdbFallbackExecutor(adb, context)
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
            val target = UiLocator.NodeQuery(description = "legacy-unicode-field", className = "android.widget.EditText",
                currentScreenSize = metrics.widthPixels to metrics.heightPixels)
            suspend fun openFixture(password: Boolean) {
                context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .putExtra("legacy_unicode_input_fixture", password).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                withTimeout(10_000) {
                    while (true) {
                        val tree = JsonParser.parseString(fallback.getUiTree()).asJsonObject
                        if (tree.get("success")?.asBoolean == true && tree.get("message").asString.contains("legacy-unicode-field")) break
                        delay(100)
                    }
                }
            }
            openFixture(false)
            val text = "中文 🙂 50%"
            assertEquals(AdbFallbackExecutor.LegacyTextResult.VERIFIED, fallback.replaceLegacyFocusedText(text, target))
            val tree = JsonParser.parseString(fallback.getUiTree()).asJsonObject.get("message").asString
            assertEquals("The fixture must contain the exact Unicode text", text, FocusedInputSnapshot.parse(tree)?.text)
            assertEquals(originalIme, shell("settings get secure default_input_method"))
            assertEquals(originalEnabled, shell("ime list -s").lines().sorted())
            val source = """{"caseName":"unicode","operationLog":{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"INPUT","encrypt":false,"operationParam":{"text":"再见世界"}},"operationNode":{"nodeType":"AccessibilityNodeTree","className":"android.widget.EditText","description":"legacy-unicode-field"}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            val step = converted.cases.single().steps.single()
            val result = PhoneAutomationSkill(context, fallback).execute(ToolCall("unicode", step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
            assertFalse(result.content, result.isError)
            assertTrue(result.content, JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            val updated = JsonParser.parseString(fallback.getUiTree()).asJsonObject.get("message").asString
            assertEquals("再见世界", FocusedInputSnapshot.parse(updated)?.text)
            assertEquals(originalIme, shell("settings get secure default_input_method"))
            assertEquals(originalEnabled, shell("ime list -s").lines().sorted())
            assertEquals(AdbFallbackExecutor.LegacyTextResult.VERIFIED, fallback.replaceLegacyFocusedText("Hello 50%", target))
            val ascii = JsonParser.parseString(fallback.getUiTree()).asJsonObject.get("message").asString
            assertEquals("Hello 50%", FocusedInputSnapshot.parse(ascii)?.text)
            openFixture(true)
            assertNotEquals(AdbFallbackExecutor.LegacyTextResult.VERIFIED, fallback.replaceLegacyFocusedText("不能输入", target))
            assertEquals(originalIme, shell("settings get secure default_input_method"))
            assertEquals(originalEnabled, shell("ime list -s").lines().sorted())
            val preserved = adb.withStableConnection(localOnly = true) {
                val previous = requireNotNull(LegacyImeRecovery.begin(context))
                val lease = LegacyImeLease.open(adb, context.packageName, previous)
                try {
                    assertTrue(lease.start())
                    LegacyImeRecovery.finish(context, false)
                    assertNull("A pending original keyboard must not be overwritten", LegacyImeRecovery.begin(context))
                    assertTrue(lease.finish())
                    LegacyImeRecovery.finish(context, true)
                    true
                } finally { lease.close(); LegacyImeRecovery.finish(context, false) }
            }
            assertEquals(true, preserved)
            val closed = adb.withStableConnection(localOnly = true) {
                val lease = LegacyImeLease.open(adb, context.packageName)
                assertTrue(lease.start())
                lease.close()
                true
            }
            assertEquals(true, closed)
            withTimeout(10_000) {
                while (shell("settings get secure default_input_method") != originalIme || shell("ime list -s").lines().sorted() != originalEnabled) delay(100)
            }
            val imeId = Regex("^[A-Za-z0-9._]+/[A-Za-z0-9._]+$")
            assertTrue(imeId.matches(originalIme))
            val alternate = originalEnabled.firstOrNull { it != originalIme && imeId.matches(it) }
            if (alternate != null) {
                val refused = adb.withStableConnection(localOnly = true) {
                    val lease = LegacyImeLease.open(adb, context.packageName, alternate)
                    try { !lease.start() } finally { lease.close() }
                }
                assertEquals(true, refused)
                assertEquals(originalIme, shell("settings get secure default_input_method"))
                assertEquals(originalEnabled, shell("ime list -s").lines().sorted())
                try {
                    val ended = adb.withStableConnection(localOnly = true) {
                        val lease = LegacyImeLease.open(adb, context.packageName)
                        try {
                            assertTrue(lease.start())
                            assertTrue(adb.executeShell("ime set '$alternate'") is AdbResult.Success)
                            assertTrue(lease.finish())
                            true
                        } finally { lease.close() }
                    }
                    assertEquals(true, ended)
                    assertEquals(alternate, shell("settings get secure default_input_method"))
                    assertEquals(originalEnabled, shell("ime list -s").lines().sorted())
                } finally { adb.executeShell("ime set '$originalIme'") }
            }
        } finally { adb.disconnect() }
    }
}
