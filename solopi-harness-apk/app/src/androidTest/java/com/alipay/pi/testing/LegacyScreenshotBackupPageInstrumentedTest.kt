package com.alipay.pi.testing

import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyScreenshotBackupPageInstrumentedTest {
    @Test fun userCanKeepOrRemoveOnlyAfterExport() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableScreenshot") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(!LegacyScreenshotStorage.hasBackups(context))
        val directory = File(context.noBackupFilesDir, "legacy-screenshot-backups")
        check(directory.isDirectory || directory.mkdirs())
        val backup = File.createTempFile("legacy-shot-backup-42-", ".png", directory).apply { writeText("backup-content") }
        val automation = instrumentation.uiAutomation
        val suffix = UUID.randomUUID().toString()
        val paths = listOf("/sdcard/Download/backup-test-a-$suffix.zip", "/sdcard/Download/backup-test-b-$suffix.zip")
        fun act(node: AccessibilityNodeInfo, label: String, action: Int, value: String?): Boolean {
            if ((node.text?.toString() == label || node.contentDescription?.toString() == label) && node.isVisibleToUser) {
                val arguments = value?.let { Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, it) } }
                if (node.performAction(action, arguments)) return true
                val parent = node.parent
                try { if (parent?.performAction(action, arguments) == true) return true } finally { parent?.recycle() }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { if (act(child, label, action, value)) return true } finally { child.recycle() }
            }
            return false
        }
        suspend fun perform(label: String, action: Int = AccessibilityNodeInfo.ACTION_CLICK, value: String? = null, scroll: Boolean = false) = withTimeout(15_000) {
            while (true) {
                val root = automation.rootInActiveWindow
                val done = try { root != null && act(root, label, action, value) } finally { root?.recycle() }
                if (done) break
                if (scroll) automation.executeShellCommand("input swipe 500 1500 500 600 250").close()
                delay(150)
            }
        }
        fun readFile(path: String): ByteArray = automation.executeShellCommand("cat $path").use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes() }
        }
        suspend fun waitLabel(label: String) = withTimeout(15_000) {
            fun contains(node: AccessibilityNodeInfo): Boolean {
                if (node.text?.toString() == label) return true
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    if (try { contains(child) } finally { child.recycle() }) return true
                }
                return false
            }
            while (true) {
                val root = automation.rootInActiveWindow
                val found = try { root != null && contains(root) } finally { root?.recycle() }
                if (found) break
                delay(100)
            }
        }
        try {
            context.startActivity(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "settings").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            suspend fun export(path: String) {
                perform(context.getString(R.string.screenshot_backup_export), scroll = true)
                perform("solopi-screenshot-backups.zip", AccessibilityNodeInfo.ACTION_SET_TEXT, path.substringAfterLast('/'))
                perform("SAVE")
                waitLabel(context.getString(R.string.screenshot_backup_discard_title))
                val bytes = withTimeout(10_000) { while (true) {
                    val data = readFile(path)
                    if (data.isNotEmpty()) return@withTimeout data
                    delay(100)
                }; @Suppress("UNREACHABLE_CODE") byteArrayOf() }
                ZipInputStream(bytes.inputStream()).use { zip ->
                    assertEquals("backup-1.png", requireNotNull(zip.nextEntry).name)
                    assertEquals("backup-content", zip.readBytes().toString(Charsets.UTF_8))
                }
            }
            export(paths[0])
            perform(context.getString(R.string.screenshot_backup_keep))
            assertTrue(backup.exists())
            export(paths[1])
            perform(context.getString(R.string.screenshot_backup_discard_confirm))
            withTimeout(10_000) { while (backup.exists()) delay(100) }
            assertFalse(LegacyScreenshotStorage.hasBackups(context))
        } finally {
            backup.delete()
            paths.forEach { automation.executeShellCommand("rm -f $it").close() }
        }
    }
}
