package com.alipay.pi.testing

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyAlertInstrumentedTest {
    @Test fun unreadableOrMismatchedPermissionFailsWithoutAdbAndUsesLocalFallback() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableMismatchedPermission") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_permission_system", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        var lastRootId = -1
        var lastActiveIds = emptyList<Int>()
        val mismatchFound = withTimeoutOrNull(15_000) {
            while (true) {
                val service = AccessibilityCoreService.instance
                val root = service?.rootInActiveWindow
                val windows = service?.windows.orEmpty()
                val mismatch = try {
                    val active = windows.filter { it.isActive && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                    lastRootId = root?.windowId ?: -1
                    lastActiveIds = active.map { it.id }
                    active.size == 1 && (root == null || active.single().id != root.windowId)
                } finally { root?.recycle(); windows.forEach { it.recycle() } }
                if (mismatch) return@withTimeoutOrNull true
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        assertTrue("Window mismatch was not established: root=$lastRootId active=$lastActiveIds", mismatchFound == true)
        fun call() = ToolCall("permission", "phone_handle_alert", com.google.gson.JsonObject().apply { addProperty("legacy_permission", true) })
        val noAdb = PhoneAutomationSkill(context).execute(call())
        val noAdbResult = JsonParser.parseString(noAdb.content).asJsonObject
        assertFalse("A mismatched root must fail instead of reporting no dialog", noAdbResult.get("success").asBoolean)
        assertFalse(noAdbResult.get("retryable").asBoolean)
        assertFalse(context.packageManager.checkPermission("android.permission.CAMERA", "com.alipay.pi.test") == android.content.pm.PackageManager.PERMISSION_GRANTED)
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            val result = PhoneAutomationSkill(context, AdbFallbackExecutor(adb, context)).execute(call())
            assertTrue(result.content, !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            assertTrue(context.packageManager.checkPermission("android.permission.CAMERA", "com.alipay.pi.test") == android.content.pm.PackageManager.PERMISSION_GRANTED)
        } finally { adb.disconnect() }
    }
    @Test fun legacyPermissionFallsBackWhenAccessibilityWindowHidden() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableHiddenPermissionWindow") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            val fallback = AdbFallbackExecutor(adb, context)
            val skill = PhoneAutomationSkill(context, fallback)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_permission_system", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(15_000) {
                while (true) {
                    val tree = JsonParser.parseString(fallback.getUiTree()).asJsonObject.get("message").asString
                    if (tree.contains("permission_allow_foreground_only_button")) break
                    delay(100)
                }
            }
            val root = AccessibilityCoreService.instance?.getActiveWindowRoot()
            try { assertTrue("System window must be hidden from accessibility for this test", root == null) } finally { root?.recycle() }
            val result = skill.execute(ToolCall("permission", "phone_handle_alert", com.google.gson.JsonObject().apply { addProperty("legacy_permission", true) }))
            assertTrue(result.content, !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            assertTrue(context.packageManager.checkPermission("android.permission.CAMERA", "com.alipay.pi.test") == android.content.pm.PackageManager.PERMISSION_GRANTED)
        } finally { adb.disconnect() }
    }

    @Test fun legacyPermissionHandlesSystemCameraDialogWithAccessibility() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLegacyAlert") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val skill = PhoneAutomationSkill(context)
        context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            .putExtra("legacy_permission_system", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        var rootSeen = false
        var controllerSeen = false
        var childCount = -1
        var rootWindowId = -1
        var activeWindowIds: List<Int> = emptyList()
        val found = withTimeoutOrNull(15_000) {
            while (true) {
                val root = AccessibilityCoreService.instance?.getActiveWindowRoot()
                val ready = try {
                    if (root != null) { rootSeen = true; childCount = root.childCount; rootWindowId = root.windowId; controllerSeen = root.packageName?.toString() == "com.android.permissioncontroller" }
                    val windows = AccessibilityCoreService.instance?.windows.orEmpty()
                    try { activeWindowIds = windows.filter { it.isActive }.map { it.id } }
                    finally { windows.forEach { it.recycle() } }
                    listOf("com.android.permissioncontroller:id/permission_allow_foreground_only_button", "com.android.packageinstaller:id/permission_allow_button")
                        .any { id -> root?.findAccessibilityNodeInfosByViewId(id).orEmpty().let { nodes ->
                            try { nodes.isNotEmpty() } finally { nodes.forEach { it.recycle() } }
                        } }
                } finally { root?.recycle() }
                if (ready) return@withTimeoutOrNull true
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE") false
        }
        assertTrue("Permission window not readable: root=$rootSeen controller=$controllerSeen children=$childCount rootWindow=$rootWindowId activeWindows=$activeWindowIds", found == true)
        val result = skill.execute(ToolCall("permission", "phone_handle_alert", com.google.gson.JsonObject().apply { addProperty("legacy_permission", true) }))
        assertTrue(result.content, !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
        assertTrue(context.packageManager.checkPermission("android.permission.CAMERA", "com.alipay.pi.test") == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }

    @Test fun legacyPermissionHandlesSystemCameraDialogWithLocalAdb() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableLegacyAlertAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            val fallback = AdbFallbackExecutor(adb, context)
            val skill = PhoneAutomationSkill(context, fallback)
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_permission_system", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(15_000) {
                while (true) {
                    val tree = JsonParser.parseString(fallback.getUiTree()).asJsonObject.get("message").asString
                    if (tree.contains("permission_allow_foreground_only_button") || tree.contains("permission_allow_button")) break
                    delay(100)
                }
            }
            val result = skill.execute(ToolCall("permission", "phone_handle_alert", com.google.gson.JsonObject().apply { addProperty("legacy_permission", true) }))
            assertTrue(result.content, !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean)
            assertTrue("Camera permission should be granted to the test fixture", context.packageManager.checkPermission("android.permission.CAMERA", "com.alipay.pi.test") == android.content.pm.PackageManager.PERMISSION_GRANTED)
        } finally { adb.disconnect() }
    }

    @Test fun legacyPermissionHandlesSequentialButtonsWithAccessibility() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLegacyAlert") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val skill = PhoneAutomationSkill(context)
        val source = """{"caseName":"permission","operationLog":{"steps":[{"stepId":"permission","operationMethod":{"actionEnum":"HANDLE_PERMISSION_ALERT","encrypt":false}}]}}"""
        val step = SoloPiCaseConverter.convert(source).cases.single().steps.single()
        suspend fun tree(): String = skill.execute(ToolCall("tree", "phone_get_ui_tree", com.google.gson.JsonObject())).content
        suspend fun run(mode: String): Boolean {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_permission_fixture", mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(10_000) { while (!tree().contains("permission $mode")) delay(100) }
            val result = skill.execute(ToolCall(mode, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
            return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
        }
        assertTrue(run("none")); assertFalse(tree().contains("wrong"))
        assertFalse(run("ambiguous")); assertFalse(tree().contains("wrong"))
        assertTrue("Sequential permission action failed", run("sequence"))
        assertTrue("Both buttons should be handled", tree().contains("done"))
    }

    @Test fun legacyPermissionHandlesNoPromptAndSequentialButtonsWithLocalAdb() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableLegacyAlertAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            val fallback = AdbFallbackExecutor(adb, context)
            val skill = PhoneAutomationSkill(context, fallback)
            val source = """{"caseName":"permission","operationLog":{"steps":[{"stepId":"permission","operationMethod":{"actionEnum":"HANDLE_PERMISSION_ALERT","encrypt":false}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            val step = converted.cases.single().steps.single()
            suspend fun tree(): String = JsonParser.parseString(fallback.getUiTree()).asJsonObject.get("message").asString
            suspend fun run(mode: String): Boolean {
                context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .putExtra("legacy_permission_fixture", mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                withTimeout(10_000) { while (!tree().contains("permission $mode")) delay(100) }
                val result = skill.execute(ToolCall(mode, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
            }
            assertTrue(run("none")); assertFalse(tree().contains("wrong"))
            assertFalse(run("ambiguous")); assertFalse(tree().contains("wrong"))
            assertTrue(run("sequence")); assertTrue(tree().contains("handled twice"))
        } finally { adb.disconnect() }
    }

    @Test fun legacyAlertWorksWithLocalAdbWhenAccessibilityIsDisabled() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableLegacyAlertAdb") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertFalse("Accessibility must be disabled for this test", AccessibilityCoreService.isRunning())
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue("Local ADB must be connected", adb.isLocalConnected)
            val source = """{"caseName":"alert","operationLog":{"steps":[{"stepId":"alert","operationMethod":{"actionEnum":"HANDLE_ALERT","encrypt":false}}]}}"""
            val converted = SoloPiCaseConverter.convert(source)
            assertTrue(converted.error, converted.isSuccess)
            val step = converted.cases.single().steps.single()
            val fallback = AdbFallbackExecutor(adb, context)
            val skill = PhoneAutomationSkill(context, fallback)
            suspend fun containsText(text: String): Boolean {
                val result = JsonParser.parseString(fallback.getUiTree()).asJsonObject
                return result.get("success")?.asBoolean == true && result.get("message").asString.contains(text)
            }
            suspend fun runFixture(mode: String): Boolean {
                context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                    .putExtra("legacy_alert_fixture", mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                val expected = when (mode) { "none" -> "下一步说明"; "ambiguous" -> "确定"; else -> "下一步" }
                withTimeout(10_000) {
                    while (true) {
                        if (containsText(expected)) break
                        delay(100)
                    }
                }
                delay(750)
                val result = skill.execute(ToolCall(mode, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                assertFalse(result.content, result.isError)
                return JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
            }
            assertTrue(runFixture("none"))
            assertFalse(runFixture("ambiguous"))
            assertFalse(containsText("clicked"))
            assertTrue(runFixture("one"))
            assertTrue(containsText("clicked"))
        } finally { adb.disconnect() }
    }

    @Test fun sourceActionHandlesMissingUniqueAndAmbiguousLabels() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLegacyAlert") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val source = """{"caseName":"alert","operationLog":{"steps":[{"stepId":"alert","operationMethod":{"actionEnum":"HANDLE_ALERT","encrypt":false}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        val step = converted.cases.single().steps.single()
        val skill = PhoneAutomationSkill(context)
        suspend fun runFixture(mode: String): Boolean {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_alert_fixture", mode).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val expected = when (mode) { "none" -> "下一步说明"; "ambiguous" -> "确定"; else -> "下一步" }
            withTimeout(10_000) {
                while (true) {
                    val root = AccessibilityCoreService.instance?.getActiveWindowRoot()
                    val ready = try { root?.findAccessibilityNodeInfosByText(expected)?.isNotEmpty() == true } finally { root?.recycle() }
                    if (ready) break
                    delay(100)
                }
            }
            delay(750)
            val result = skill.execute(ToolCall(mode, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
            return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
        }
        assertTrue(runFixture("none"))
        var root = requireNotNull(AccessibilityCoreService.instance?.getActiveWindowRoot())
        try { assertTrue(root.findAccessibilityNodeInfosByText("下一步说明").isNotEmpty()) } finally { root.recycle() }
        assertFalse(runFixture("ambiguous"))
        root = requireNotNull(AccessibilityCoreService.instance?.getActiveWindowRoot())
        try { assertTrue(root.findAccessibilityNodeInfosByText("clicked").isEmpty()) } finally { root.recycle() }
        assertTrue(runFixture("one"))
        root = requireNotNull(AccessibilityCoreService.instance?.getActiveWindowRoot())
        try { assertTrue(root.findAccessibilityNodeInfosByText("clicked").isNotEmpty()) } finally { root.recycle() }
    }
}
