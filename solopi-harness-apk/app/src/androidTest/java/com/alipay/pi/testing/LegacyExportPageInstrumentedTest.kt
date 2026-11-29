package com.alipay.pi.testing

import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import com.alipay.pi.debug.PhoneGateTestEntryPoint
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
import java.io.FileInputStream
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@RunWith(AndroidJUnit4::class)
class LegacyExportPageInstrumentedTest {
    @Test fun largeSingleCaseCanBeReadAfterSave() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLargeSingleCase") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
        val repository = deps.tests()
        val content = "x".repeat(65_530) + "中文😀" + "x".repeat(2_500_000)
        val id = repository.saveCase("large single fixture", "", listOf(
            com.alipay.pi.data.model.TestStep(toolName = "phone_wait", arguments = mapOf("seconds" to 0.0, "fixture" to content))
        ))
        var importedId: String? = null
        var runId: String? = null
        try {
            val stored = requireNotNull(repository.getCase(id))
            assertEquals(content, repository.decodeSteps(stored.stepsJson).single().arguments["fixture"])
            assertNull(stored.legacyOperationLog)
            val exported = requireNotNull(repository.exportCase(id))
            assertEquals(content, JsonParser.parseString(exported).asJsonObject.getAsJsonArray("steps")[0]
                .asJsonObject.getAsJsonObject("arguments").get("fixture").asString)
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): Boolean {
                node ?: return false
                if (predicate(node)) return true
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try { if (find(child, predicate)) return true } finally { child.recycle() }
                }
                return false
            }
            context.startActivity(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            android.util.Log.i("LargeCasePage", "waiting for case")
            withTimeout(15_000) { while (true) {
                val root = automation.rootInActiveWindow
                val clicked = try { find(root) { node ->
                    if (node.text?.toString() != "large single fixture") false else {
                        val parent = node.parent
                        try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) || parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
                        finally { parent?.recycle() }
                    }
                } } finally { root?.recycle() }
                if (clicked) break
                delay(100)
            } }
            android.util.Log.i("LargeCasePage", "waiting for summary")
            withTimeout(15_000) { while (true) {
                val root = automation.rootInActiveWindow
                val found = try { find(root) { node -> node.text?.toString()?.let { it.contains("fixture=") && it.length < 1000 && it.contains("…") } == true } }
                    finally { root?.recycle() }
                if (found) break
                automation.executeShellCommand("input swipe 500 1400 500 700 300").use { fd ->
                    FileInputStream(fd.fileDescriptor).use { it.readBytes() }
                }
                delay(100)
            } }
            val imported = repository.importCasesDetailed(exported)
            assertTrue(imported.error, imported.isSuccess)
            importedId = imported.caseIds.single()
            repository.updateCase(requireNotNull(importedId), name = "large edited fixture")
            assertEquals(content, repository.decodeSteps(requireNotNull(repository.getCase(requireNotNull(importedId))).stepsJson).single().arguments["fixture"])
            runId = withTimeout(60_000) { deps.engine().runSingleCase(requireNotNull(importedId), includePostProcessing = false, options = ReplayOptions(restartApp = false)) }
            assertEquals(com.alipay.pi.data.model.TestStatus.PASSED, repository.getReportsByRun(requireNotNull(runId)).single().status)
            val dao = deps.database().testCaseDao()
            val updated = stored.copy(legacyOperationLog = content, legacySourceMetadataJson = "", legacySnapshotFingerprint = "中文😀")
            dao.upsert(updated)
            assertEquals(updated, repository.getCase(id))
            assertEquals(updated, repository.findCasesByName("large single fixture").single())
        } finally { runId?.let { repository.deleteRun(it) }; importedId?.let { repository.deleteCase(it) }; repository.deleteCase(id) }
    }
    @Test fun oversizedExportWarnsBeforeChoosingFile() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLargeExport") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.uiAutomation
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
        val ids = mutableListOf<String>()
        fun click(node: AccessibilityNodeInfo?, label: String): Boolean {
            node ?: return false
            if ((node.text?.toString() == label || node.contentDescription?.toString() == label) && node.isVisibleToUser) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                var parent = node.parent
                while (parent != null) {
                    val current = parent
                    try { if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true; parent = current.parent }
                    finally { current.recycle() }
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { if (click(child, label)) return true } finally { child.recycle() }
            }
            return false
        }
        suspend fun perform(label: String) = withTimeout(20_000) {
            android.util.Log.i("LargeExportFixture", "waiting for $label")
            while (true) {
                val root = automation.rootInActiveWindow
                val done = try { click(root, label) } finally { root?.recycle() }
                if (done) { android.util.Log.i("LargeExportFixture", "completed $label"); break }
                delay(100)
            }
        }
        fun contains(node: AccessibilityNodeInfo?, label: String): Boolean {
            node ?: return false
            if (node.text?.toString() == label) return true
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { if (contains(child, label)) return true } finally { child.recycle() }
            }
            return false
        }
        try {
            val largeRows = InstrumentationRegistry.getArguments().getString("largeRows") == "1"
            repeat(if (largeRows) 20 else 160) { index -> ids += deps.tests().saveCase("large-$index", "", listOf(
                com.alipay.pi.data.model.TestStep(toolName = "phone_press_back", arguments = mapOf("fixture" to "x".repeat(if (largeRows) 300_000 else 40_000)))
            )) }
            val loaded = deps.tests().getAllCases().filter { it.id in ids }
            assertEquals(ids.size, loaded.size)
            assertTrue(loaded.all { it.stepsJson.contains("fixture") })
            context.startActivity(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            perform(context.getString(R.string.test_case_export_all))
            perform(context.getString(R.string.test_case_choose_file))
            android.util.Log.i("LargeExportFixture", "waiting for warning")
            withTimeout(20_000) { while (true) {
                val root = automation.rootInActiveWindow
                val found = try { contains(root, context.getString(R.string.test_case_export_size_warning_title)) } finally { root?.recycle() }
                if (found) break
                delay(100)
            } }
            perform(context.getString(R.string.common_cancel))
            withTimeout(5_000) { while (true) {
                val root = automation.rootInActiveWindow
                val packageName = try { root?.packageName?.toString() } finally { root?.recycle() }
                if (packageName == context.packageName) break
                delay(100)
            } }
        } finally { ids.forEach { deps.tests().deleteCase(it) } }
    }
    @Test fun missingSelectedCaseShowsErrorInsteadOfCreatingPartialExport() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableExportPage") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.uiAutomation
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
        val id = deps.tests().saveCase("missing-export-fixture", "", listOf(com.alipay.pi.data.model.TestStep(toolName = "phone_press_back")))
        val errorObserved = java.util.concurrent.atomic.AtomicBoolean(false)
        fun act(node: AccessibilityNodeInfo?, label: String): Boolean {
            node ?: return false
            if ((node.text?.toString() == label || node.contentDescription?.toString() == label) && node.isVisibleToUser) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val parent = node.parent
                try { if (parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true } finally { parent?.recycle() }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { if (act(child, label)) return true } finally { child.recycle() }
            }
            return false
        }
        suspend fun click(label: String) = withTimeout(15_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val done = try { act(root, label) } finally { root?.recycle() }
                if (done) break
                delay(100)
            }
        }
        try {
            context.startActivity(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            click(context.getString(R.string.test_case_export_all))
            deps.tests().deleteCase(id)
            automation.setOnAccessibilityEventListener { event ->
                if (event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                    event.text.any { it.toString() == context.getString(R.string.test_case_export_prepare_failed) }) errorObserved.set(true)
            }
            click(context.getString(R.string.test_case_choose_file))
            withTimeout(10_000) { while (!errorObserved.get()) delay(100) }
            assertEquals(context.packageName, automation.rootInActiveWindow?.let { root -> try { root.packageName?.toString() } finally { root.recycle() } })
        } finally { automation.setOnAccessibilityEventListener(null); deps.tests().deleteCase(id) }
    }
    @Test fun customKeyIsUsedByPageExport() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableExportPage") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.uiAutomation
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
        val seed = "fixture-custom-seed"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(LegacySoloPiCrypto.deriveKey(seed), "AES"))
        }
        val encrypted = cipher.doFinal("hello".toByteArray()).joinToString("") { "%02X".format(it.toInt() and 255) }
        val log = """{"steps":[{"stepId":"input","operationMethod":{"actionEnum":"INPUT_GLOBAL","encrypt":true,"operationParam":{"text":"$encrypted"}}}]}"""
        val caseName = "export page fixture-${UUID.randomUUID()}"
        val source = com.google.gson.JsonObject().apply { addProperty("caseName", caseName); addProperty("operationLog", log) }
        val id = deps.tests().importCasesDetailed(source.toString(), seed).caseIds.single()
        var importedId: String? = null
        var uiImportedIds: List<String> = emptyList()
        val fileName = "solopi-export-fixture-${UUID.randomUUID()}.json"
        val path = "/sdcard/Download/$fileName"
        val original = requireNotNull(deps.database().testCaseDao().getById(id))
        val old = original.copy(stepsJson = Gson().toJson(deps.tests().decodeSteps(original.stepsJson).map {
            it.copy(arguments = it.arguments - "legacy_global_input")
        }))
        deps.database().testCaseDao().upsert(old.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(old)))
        fun shell(command: String) = automation.executeShellCommand(command).use { fd -> FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) } }
        fun act(node: AccessibilityNodeInfo, label: String, action: Int, value: String?): Boolean {
            if ((node.text?.toString() == label || node.contentDescription?.toString() == label) && node.isVisibleToUser) {
                val bundle = value?.let { Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, it) } }
                if (node.performAction(action, bundle)) return true
                var parent = node.parent
                while (parent != null) {
                    val current = parent
                    try { if (current.performAction(action, bundle)) return true; parent = current.parent }
                    finally { current.recycle() }
                }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { if (act(child, label, action, value)) return true } finally { child.recycle() }
            }
            return false
        }
        fun labels(node: AccessibilityNodeInfo): List<String> = buildList {
            if (!node.isEditable) node.text?.toString()?.let { add(it) }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { addAll(labels(child)) } finally { child.recycle() }
            }
        }
        suspend fun perform(label: String, action: Int = AccessibilityNodeInfo.ACTION_CLICK, value: String? = null) = withTimeout(15_000) {
            android.util.Log.i("LegacyExportFixture", "waiting for $label")
            while (true) {
                val root = automation.rootInActiveWindow
                val done = try { root != null && act(root, label, action, value) } finally { root?.recycle() }
                if (done) { android.util.Log.i("LegacyExportFixture", "completed $label"); break }
                delay(100)
            }
        }
        try {
            context.startActivity(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            perform(context.getString(R.string.test_case_export_all))
            perform(context.getString(R.string.test_case_legacy_seed), AccessibilityNodeInfo.ACTION_SET_TEXT, "wrong-key")
            perform(context.getString(R.string.test_case_choose_file))
            withTimeout(10_000) { while (true) {
                val root = automation.rootInActiveWindow
                val found = try { root != null && labels(root).contains(context.getString(R.string.test_case_export_snapshot_warning_title)) }
                    finally { root?.recycle() }
                if (found) break
                delay(100)
            } }
            perform(context.getString(R.string.common_cancel))
            perform(context.getString(R.string.test_case_export_all))
            perform(context.getString(R.string.test_case_legacy_seed), AccessibilityNodeInfo.ACTION_SET_TEXT, seed)
            perform(context.getString(R.string.test_case_choose_file))
            if (InstrumentationRegistry.getArguments().getString("rotateExportPicker") == "1") {
                automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
                delay(1_000)
            }
            perform("solopi-ai-cases.json", AccessibilityNodeInfo.ACTION_SET_TEXT, fileName)
            perform("SAVE")
            val exported = withTimeout(15_000) {
                var text: String
                do { text = shell("cat $path 2>/dev/null"); if (text.isBlank()) delay(100) } while (text.isBlank())
                text
            }
            assertFalse(exported.contains(seed))
            val document = JsonParser.parseString(exported).asJsonArray.map { it.asJsonObject }
                .single { it.get("name")?.asString == caseName }
            assertTrue(document.has("legacySource"))
            assertTrue(document.getAsJsonArray("steps")[0].asJsonObject.getAsJsonObject("arguments").get("legacy_global_input").asBoolean)
            val imported = deps.tests().importCasesDetailed(document.toString(), seed)
            assertTrue(imported.error, imported.isSuccess)
            importedId = imported.caseIds.single()
            if (InstrumentationRegistry.getArguments().getString("rotateExportPicker") == "1") {
                automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0)
                delay(1_500)
                val before = deps.tests().getAllCases().map { it.id }.toSet()
                perform(context.getString(R.string.test_case_import))
                perform(context.getString(R.string.test_case_legacy_seed), AccessibilityNodeInfo.ACTION_SET_TEXT, seed)
                perform(context.getString(R.string.test_case_choose_file))
                automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
                delay(1_000)
                perform(fileName)
                withTimeout(15_000) {
                    while (true) {
                        uiImportedIds = deps.tests().getAllCases().filter { it.id !in before }.map { it.id }
                        if (uiImportedIds.isNotEmpty()) break
                        delay(100)
                    }
                }
                val uiCase = deps.tests().getAllCases().single { it.id in uiImportedIds && it.name == caseName }
                assertNotNull(uiCase.legacyOperationLog)
            }
        } finally {
            automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
            uiImportedIds.forEach { deps.tests().deleteCase(it) }
            importedId?.let { deps.tests().deleteCase(it) }
            deps.tests().deleteCase(id)
            shell("rm -f $path")
        }
    }
}
