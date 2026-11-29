package com.alipay.pi.ui.record

import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.testing.DirectRecordingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LongInputWarningInstrumentedTest {
    @Test fun incompleteDraftRequiresConfirmationBeforeSaving() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val saves = java.util.concurrent.atomic.AtomicInteger()
        val automation = instrumentation.uiAutomation
        val serviceInfo = automation.serviceInfo
        serviceInfo.flags = serviceInfo.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo
        try {
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply {
                setContent { MaterialTheme { Box(Modifier.padding(bottom = 80.dp)) {
                    RecordingDraftEditor(DirectRecordingState(inputTooLong = true, steps = listOf(TestStep(toolName = "phone_press_back"))),
                        { _, _ -> }, {}, {}, {}, { _, _ -> saves.incrementAndGet() })
                } } }
            }) }
            val seenLabels = mutableSetOf<String>()
            fun find(node: AccessibilityNodeInfo?, text: String): android.graphics.Rect? {
                node ?: return null
                node.text?.toString()?.let { value ->
                    val rect = android.graphics.Rect().also(node::getBoundsInScreen)
                    seenLabels.add("$value ${node.isVisibleToUser} $rect")
                }
                if (node.text?.toString() == text && node.isVisibleToUser) return android.graphics.Rect().also(node::getBoundsInScreen)
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    try { find(child, text)?.let { return it } } finally { child.recycle() }
                }
                return null
            }
            fun tap(label: String) {
                var bounds: android.graphics.Rect? = null
                repeat(20) {
                    instrumentation.waitForIdleSync()
                    val activeRoot = automation.rootInActiveWindow
                    try { if (bounds == null) bounds = find(activeRoot, label) } finally { activeRoot?.recycle() }
                    val windows = automation.windows
                    for (window in windows.asReversed()) {
                        val root = window.root
                        try { if (bounds == null) bounds = find(root, label) } finally { root?.recycle() }
                        window.recycle()
                    }
                    if (bounds == null) Thread.sleep(100)
                }
                val rect = requireNotNull(bounds) { "Missing button: $label; saw $seenLabels" }
                instrumentation.uiAutomation.executeShellCommand("input tap ${rect.centerX()} ${rect.centerY()}").use { fd ->
                    java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
                }
            }
            tap(context.getString(R.string.common_save))
            assertEquals(0, saves.get())
            tap(context.getString(R.string.common_cancel))
            assertEquals(0, saves.get())
            tap(context.getString(R.string.common_save))
            tap(context.getString(R.string.record_incomplete_save))
            instrumentation.waitForIdleSync()
            assertEquals(1, saves.get())
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
    @Test fun draftDisplaysLongInputWarning() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        try {
            instrumentation.runOnMainSync { activity.setContentView(ComposeView(activity).apply {
                setContent { MaterialTheme {
                    RecordingDraftEditor(DirectRecordingState(inputTooLong = true), { _, _ -> }, {}, {}, {}, { _, _ -> })
                } }
            }) }
            val seen = mutableListOf<String>()
            fun contains(node: AccessibilityNodeInfo?, text: String): Boolean {
                node ?: return false
                node.text?.toString()?.let { seen.add(it) }
                if (node.text?.toString()?.contains(text) == true && node.isVisibleToUser) return true
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    try { if (contains(child, text)) return true } finally { child.recycle() }
                }
                return false
            }
            var found = false
            repeat(12) {
                instrumentation.waitForIdleSync()
                val root = instrumentation.uiAutomation.rootInActiveWindow
                try { if (contains(root, context.getString(R.string.record_input_too_long))) found = true }
                finally { root?.recycle() }
                if (!found) instrumentation.uiAutomation.executeShellCommand("input swipe 500 1400 500 700 300").use { fd ->
                    java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
                }
            }
            assertTrue("Visible text: $seen", found)
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
}
