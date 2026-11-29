package com.alipay.pi.testing

import android.graphics.Bitmap
import android.app.UiAutomation
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import dagger.hilt.android.EntryPointAccessors
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyScreenshotStorageInstrumentedTest {
    @Test fun discardRequiresTheExactExportedBackupSet() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableScreenshot") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(!LegacyScreenshotStorage.hasBackups(context))
        val dir = File(context.noBackupFilesDir, "legacy-screenshot-backups")
        check(dir.isDirectory || dir.mkdirs())
        val first = File.createTempFile("legacy-shot-backup-1-", ".png", dir).apply { writeText("original") }
        val second = File.createTempFile("legacy-shot-backup-2-", ".partial", dir).apply { writeText("partial") }
        var extra: File? = null
        try {
            val exported = LegacyScreenshotStorage.exportBackups(context, java.io.ByteArrayOutputStream())
            first.writeText("modified")
            assertFalse(LegacyScreenshotStorage.discardExportedBackups(context, exported).complete)
            assertTrue(first.exists() && second.exists())
            first.writeText("original")
            extra = File.createTempFile("legacy-shot-backup-3-", ".png", dir).apply { writeText("new") }
            assertFalse(LegacyScreenshotStorage.discardExportedBackups(context, exported).complete)
            assertTrue(first.exists() && second.exists() && requireNotNull(extra).exists())
            requireNotNull(extra).delete(); extra = null
            val result = LegacyScreenshotStorage.discardExportedBackups(context, exported)
            assertTrue(result.complete)
            assertEquals(2, result.deleted)
            assertFalse(first.exists() || second.exists())
        } finally { first.delete(); second.delete(); extra?.delete() }
    }
    @Test fun exportsCompletedAndPartialBackupsWithoutRemovingThem() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableScreenshot") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(!LegacyScreenshotStorage.hasBackups(context))
        val dir = File(context.noBackupFilesDir, "legacy-screenshot-backups")
        check(dir.isDirectory || dir.mkdirs())
        val complete = File.createTempFile("legacy-shot-backup-1-", ".png", dir).apply { writeText("complete") }
        val partial = File.createTempFile("legacy-shot-backup-2-", ".partial", dir).apply { writeText("partial") }
        try {
            val output = java.io.ByteArrayOutputStream()
            LegacyScreenshotStorage.exportBackups(context, output)
            val entries = mutableMapOf<String, String>()
            java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(output.toByteArray())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                }
            }
            assertEquals("complete", entries["backup-1.png"])
            assertEquals("partial", entries["backup-2.partial"])
            assertThrows(java.io.IOException::class.java) {
                LegacyScreenshotStorage.exportBackups(context, object : java.io.OutputStream() {
                    override fun write(value: Int) { throw java.io.IOException("fixture") }
                })
            }
            assertEquals("complete", complete.readText())
            assertEquals("partial", partial.readText())
        } finally { complete.delete(); partial.delete() }
    }

    @Test fun unresolvedBackupPreventsAnotherReplacement() {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && InstrumentationRegistry.getArguments().getString("disposableScreenshot") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fixture-${UUID.randomUUID()}"
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val uri = Uri.parse(LegacyScreenshotStorage.save(context, name, bitmap))
        val backupDir = File(context.noBackupFilesDir, "legacy-screenshot-backups")
        check(backupDir.isDirectory || backupDir.mkdirs())
        val backups = mutableListOf<File>()
        try {
            bitmap.eraseColor(Color.BLUE)
            for (suffix in listOf(".png", ".partial")) {
                val backup = File.createTempFile("legacy-shot-backup-${android.content.ContentUris.parseId(uri)}-", suffix, backupDir)
                backups += backup
                backup.writeText("unresolved")
                assertThrows(LegacyScreenshotStorage.UnresolvedBackupException::class.java) {
                    LegacyScreenshotStorage.save(context, name, bitmap)
                }
                assertEquals("unresolved", backup.readText())
                backup.delete()
            }
            val decoded = requireNotNull(context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream))
            try { assertEquals(Color.RED, decoded.getPixel(0, 0)) } finally { decoded.recycle() }
        } finally {
            backups.forEach { it.delete() }
            context.contentResolver.delete(uri, null, null)
            bitmap.recycle()
        }
    }
    @Test fun legacyScreenshotWithoutPermissionFailsBeforeCapture() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT < 29 && InstrumentationRegistry.getArguments().getString("storageDenied") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val result = PhoneAutomationSkill(context).execute(ToolCall("denied", "phone_screenshot", JsonObject().apply {
            addProperty("legacy_screenshot_name", "fixture")
        }))
        val json = JsonParser.parseString(result.content).asJsonObject
        assertFalse(json.get("success").asBoolean)
        assertFalse(json.get("retryable").asBoolean)
        assertTrue(json.get("message").asString.contains("storage permission"))
        assertFalse(json.has("legacy_screenshot_output"))
    }
    @Test fun fullBackupQuotaPreservesExistingImageAndBackups() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableScreenshot") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fixture-${UUID.randomUUID()}"
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        val uri = Uri.parse(LegacyScreenshotStorage.save(context, name, bitmap))
        val backups = mutableListOf<File>()
        try {
            val backupDir = File(context.noBackupFilesDir, "legacy-screenshot-backups")
            check(backupDir.isDirectory || backupDir.mkdirs())
            repeat(4) {
                backups += File.createTempFile("legacy-shot-backup-fixture-", ".png", backupDir).apply { writeText("fixture") }
            }
            bitmap.eraseColor(Color.BLUE)
            assertThrows(IllegalStateException::class.java) { LegacyScreenshotStorage.save(context, name, bitmap) }
            assertTrue(backups.all { it.readText() == "fixture" })
            val decoded = requireNotNull(context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream))
            try { assertEquals(Color.RED, decoded.getPixel(0, 0)) } finally { decoded.recycle() }
        } finally {
            backups.forEach { it.delete() }
            context.contentResolver.delete(uri, null, null)
            bitmap.recycle()
        }
    }

    @Test fun oversizedExistingMediaIsNotModified() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fixture-${UUID.randomUUID()}"
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val uri = Uri.parse(LegacyScreenshotStorage.save(context, name, bitmap))
        try {
            requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { out ->
                val block = ByteArray(8192) { 0x5a }
                repeat((LegacyScreenshotStorage.MAX_BACKUP_BYTES / block.size).toInt()) { out.write(block) }
                out.write(0x33)
            }
            assertThrows(IllegalArgumentException::class.java) { LegacyScreenshotStorage.save(context, name, bitmap) }
            var length = 0L
            var last = -1
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                val block = ByteArray(8192)
                while (true) {
                    val count = input.read(block)
                    if (count < 0) break
                    length += count
                    if (count > 0) last = block[count - 1].toInt() and 0xff
                }
            }
            assertEquals(LegacyScreenshotStorage.MAX_BACKUP_BYTES + 1, length)
            assertEquals(0x33, last)
        } finally {
            context.contentResolver.delete(uri, null, null)
            bitmap.recycle()
        }
    }

    @Test fun convertedScreenshotUsesResolvedNameAndOriginalDimensions() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 30)
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableScreenshot") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = automation.executeShellCommand(command).use { fd ->
            java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        }
        context.startActivity(Intent().setClassName("com.alipay.pi", "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
        shell("settings put secure accessibility_enabled 1")
        withTimeout(30_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val log = """{"steps":[{"stepId":"shot","operationMethod":{"actionEnum":"SCREENSHOT","encrypt":false,"operationParam":{"text":"${'$'}{name}"}}}]}"""
        val source = JsonObject().apply { addProperty("caseName", "screenshot fixture"); addProperty("operationLog", log) }
        val converted = SoloPiCaseConverter.convert(listOf(source))
        assertTrue(converted.error, converted.isSuccess)
        val name = "fixture-${UUID.randomUUID()}"
        val skill = PhoneAutomationSkill(context)
        var response: String? = null
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: com.alipay.pi.data.model.TestStep): Boolean {
                val result = skill.execute(ToolCall(step.id, step.toolName, Gson().toJsonTree(step.arguments).asJsonObject))
                response = result.content
                return !result.isError && JsonParser.parseString(result.content).asJsonObject.get("success").asBoolean
            }
            override suspend fun recordInternal(step: com.alipay.pi.data.model.TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
        }
        assertFalse(ReplayRuntimeInterpreter(converted.cases.single().steps).run(hooks).completed)
        assertTrue(requireNotNull(response).contains("Invalid screenshot name"))
        assertTrue(ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("name" to name)).run(hooks).completed)
        val json = JsonParser.parseString(requireNotNull(response)).asJsonObject
        val uri = Uri.parse(json.get("legacy_screenshot_output").asString)
        try {
            val decoded = requireNotNull(context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream))
            try {
                assertEquals(json.get("screen_width").asInt, decoded.width)
                assertEquals(json.get("screen_height").asInt, decoded.height)
            } finally { decoded.recycle() }
            val backupDir = File(context.noBackupFilesDir, "legacy-screenshot-backups")
            check(backupDir.isDirectory || backupDir.mkdirs())
            val backup = File.createTempFile("legacy-shot-backup-${android.content.ContentUris.parseId(uri)}-", ".png", backupDir)
            try {
                backup.writeText("unresolved")
                val blocked = skill.execute(ToolCall("unresolved", "phone_screenshot", JsonObject().apply {
                    addProperty("legacy_screenshot_name", name)
                }))
                val failure = JsonParser.parseString(blocked.content).asJsonObject
                assertFalse(failure.get("success").asBoolean)
                assertFalse(failure.get("retryable").asBoolean)
                assertEquals("Named screenshot not replaced; previous backup requires recovery", failure.get("message").asString)
                assertEquals("unresolved", backup.readText())
                requireNotNull(context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream)).recycle()
            } finally { backup.delete() }
        } finally { context.contentResolver.delete(uri, null, null) }

        val dependencies = EntryPointAccessors.fromApplication(context.applicationContext, PhoneGateTestEntryPoint::class.java)
        val repository = dependencies.tests()
        val settings = com.alipay.pi.data.repository.RunningConfigRepository(context, Gson())
        val originalConfig = settings.runningConfigFlow.first()
        try {
            settings.updateRunningConfig { it.copy(approvalLevel = "STRICT") }
            val blocked = dependencies.registry().executeTool(ToolCall("strict", "phone_screenshot", JsonObject().apply {
                addProperty("legacy_screenshot_name", "fixture-strict")
            }))
            assertTrue(blocked.isError && blocked.content.startsWith("APPROVAL_REQUIRED"))
            val ordinary = dependencies.registry().executeTool(ToolCall("strict-read", "phone_screenshot", JsonObject()))
            assertFalse(ordinary.content.startsWith("APPROVAL_REQUIRED"))
        } finally { settings.saveRunningConfig(originalConfig) }
        val roomName = "fixture-${UUID.randomUUID()}"
        val fixedSource = source.deepCopy().apply { addProperty("operationLog", log.replace("${'$'}{name}", roomName)) }
        val caseId = repository.importCases(fixedSource.toString()).single()
        var runId: String? = null
        var savedUri: Uri? = null
        try {
            runId = dependencies.engine().runSingleCase(caseId, includePostProcessing = false)
            val report = repository.getReportsByRun(runId).single()
            val stepResult = repository.decodeResults(report.stepsResultJson).single()
            assertEquals("passed", stepResult.status)
            val observed = JsonParser.parseString(requireNotNull(stepResult.observed)).asJsonObject
            savedUri = Uri.parse(observed.get("legacy_screenshot_output").asString)
            val bitmap = requireNotNull(context.contentResolver.openInputStream(savedUri)?.use(BitmapFactory::decodeStream))
            try {
                assertEquals(json.get("screen_width").asInt, bitmap.width)
                assertEquals(json.get("screen_height").asInt, bitmap.height)
            } finally { bitmap.recycle() }
        } finally {
            savedUri?.let { context.contentResolver.delete(it, null, null) }
            runId?.let { repository.deleteRun(it) }
            repository.deleteCase(caseId)
        }
        val failureName = "fixture-${UUID.randomUUID()}"
        val failureStep = com.alipay.pi.data.model.TestStep(
            toolName = "phone_screenshot", arguments = mapOf("legacy_screenshot_name" to failureName),
            assertion = com.alipay.pi.data.model.TestAssertion("unsupported-fixture"), maxRetries = 2, retryDelayMs = 0
        )
        val failureCase = repository.saveCase("screenshot assertion fixture", "", listOf(failureStep))
        var failureRun: String? = null
        var failureUri: Uri? = null
        try {
            failureRun = dependencies.engine().runSingleCase(failureCase, includePostProcessing = false)
            val result = repository.decodeResults(repository.getReportsByRun(failureRun).single().stepsResultJson).single()
            assertEquals("failed", result.status)
            assertEquals(true, result.toolSucceeded)
            assertEquals(false, result.retryable)
            assertEquals(1, result.attemptCount)
            failureUri = Uri.parse(JsonParser.parseString(requireNotNull(result.observed)).asJsonObject.get("legacy_screenshot_output").asString)
            requireNotNull(context.contentResolver.openInputStream(failureUri)).close()
        } finally {
            failureUri?.let { context.contentResolver.delete(it, null, null) }
            failureRun?.let { repository.deleteRun(it) }
            repository.deleteCase(failureCase)
        }
        val invalidStep = com.alipay.pi.data.model.TestStep(toolName = "phone_screenshot",
            arguments = mapOf("legacy_screenshot_name" to "../invalid"), maxRetries = 2, retryDelayMs = 0)
        val invalidCase = repository.saveCase("invalid screenshot fixture", "", listOf(invalidStep))
        var invalidRun: String? = null
        try {
            invalidRun = dependencies.engine().runSingleCase(invalidCase, includePostProcessing = false)
            val result = repository.decodeResults(repository.getReportsByRun(invalidRun).single().stepsResultJson).single()
            assertEquals("failed", result.status)
            assertEquals(false, result.retryable)
            assertEquals(1, result.attemptCount)
            assertTrue(requireNotNull(result.error).contains("Invalid screenshot name"))
        } finally {
            invalidRun?.let { repository.deleteRun(it) }
            repository.deleteCase(invalidCase)
        }
        val snapshotName = "fixture-${UUID.randomUUID()}"
        val snapshotSource = source.deepCopy().apply { addProperty("operationLog", log.replace("${'$'}{name}", snapshotName)) }
        val snapshotCase = repository.importCases(snapshotSource.toString()).single()
        val dao = dependencies.database().testCaseDao()
        val imported = requireNotNull(dao.getById(snapshotCase))
        val oldSteps = repository.decodeSteps(imported.stepsJson).map { it.copy(arguments = it.arguments - "legacy_screenshot_name") }
        val old = imported.copy(stepsJson = Gson().toJson(oldSteps))
        val snapshot = old.copy(legacySnapshotFingerprint = ReplayCaseFingerprint.of(old))
        dao.upsert(snapshot)
        var snapshotRun: String? = null
        var snapshotUri: Uri? = null
        try {
            snapshotRun = dependencies.engine().runSingleCase(snapshotCase, includePostProcessing = false)
            val result = repository.decodeResults(repository.getReportsByRun(snapshotRun).single().stepsResultJson).single()
            assertEquals("passed", result.status)
            snapshotUri = Uri.parse(JsonParser.parseString(requireNotNull(result.observed)).asJsonObject.get("legacy_screenshot_output").asString)
            requireNotNull(context.contentResolver.openInputStream(snapshotUri)).close()
            assertEquals(snapshot.stepsJson, requireNotNull(dao.getById(snapshotCase)).stepsJson)
        } finally {
            snapshotUri?.let { context.contentResolver.delete(it, null, null) }
            snapshotRun?.let { repository.deleteRun(it) }
            repository.deleteCase(snapshotCase)
        }
    }

    @Test fun legacyStorageWritesAndReplacesImage() {
        assumeTrue(Build.VERSION.SDK_INT < 29)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fixture-${UUID.randomUUID()}"
        val bitmap = Bitmap.createBitmap(137, 211, Bitmap.Config.ARGB_8888)
        var file: File? = null
        try {
            bitmap.eraseColor(Color.RED)
            file = File(LegacyScreenshotStorage.save(context, name, bitmap))
            bitmap.eraseColor(Color.BLUE)
            assertEquals(file.absolutePath, LegacyScreenshotStorage.save(context, name, bitmap))
            val decoded = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
            try {
                assertEquals(137, decoded.width)
                assertEquals(211, decoded.height)
                assertEquals(Color.BLUE, decoded.getPixel(0, 0))
            } finally { decoded.recycle() }
        } finally {
            file?.delete()
            bitmap.recycle()
        }
    }

    @Test fun publishesFullSizeImageAndReplacesOwnImage() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "fixture-${UUID.randomUUID()}"
        val bitmap = Bitmap.createBitmap(137, 211, Bitmap.Config.ARGB_8888)
        var uri: Uri? = null
        try {
            bitmap.eraseColor(Color.RED)
            uri = Uri.parse(LegacyScreenshotStorage.save(context, name, bitmap))
            bitmap.eraseColor(Color.BLUE)
            assertEquals(uri.toString(), LegacyScreenshotStorage.save(context, name, bitmap))
            val decoded = requireNotNull(context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream))
            try {
                assertEquals(137, decoded.width)
                assertEquals(211, decoded.height)
                assertEquals(Color.BLUE, decoded.getPixel(0, 0))
            } finally { decoded.recycle() }
            assertThrows(IllegalArgumentException::class.java) { LegacyScreenshotStorage.save(context, "../bad", bitmap) }
        } finally {
            uri?.let { context.contentResolver.delete(it, null, null) }
            bitmap.recycle()
        }
    }
}
