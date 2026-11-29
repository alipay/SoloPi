package com.alipay.pi.ui.record

import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.R
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingLocalAdbSetupInstrumentedTest {
    @Test fun setupOpensInRecordingAndKeepsForm() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent().setClassName(context.packageName, "com.alipay.pi.ui.MainActivity")
            .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val automation = instrumentation.uiAutomation
        val info = automation.serviceInfo
        info.flags = info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        fun find(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
            node ?: return null
            if ((node.text?.toString() == label || node.contentDescription?.toString() == label) && node.isVisibleToUser &&
                (label != context.getString(R.string.record_raw_mode) || node.isCheckable) &&
                (label != "com.alipay.pi.test" || !node.isEditable))
                return AccessibilityNodeInfo.obtain(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { find(child, label)?.let { return it } } finally { child.recycle() }
            }
            return null
        }
        fun locate(label: String): AccessibilityNodeInfo? {
            val root = automation.rootInActiveWindow
            try { find(root, label)?.let { return it } } finally { root?.recycle() }
            for (window in automation.windows.asReversed()) {
                val windowRoot = window.root
                try { find(windowRoot, label)?.let { return it } } finally { windowRoot?.recycle(); window.recycle() }
            }
            return null
        }
        fun act(label: String, action: Int = AccessibilityNodeInfo.ACTION_CLICK, value: String? = null, scroll: Boolean = false) {
            repeat(30) {
                instrumentation.waitForIdleSync()
                val node = locate(label)
                if (node != null) {
                    try {
                        val data = value?.let { Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, it) } }
                        if (node.performAction(action, data)) return
                        var parent = node.parent
                        while (parent != null) {
                            val current = parent
                            try { if (current.performAction(action, data)) return; parent = current.parent }
                            finally { current.recycle() }
                        }
                    } finally { node.recycle() }
                }
                if (scroll) automation.executeShellCommand("input swipe 500 1600 500 900 300").use { fd ->
                    java.io.FileInputStream(fd.fileDescriptor).use { it.readBytes() }
                }
                Thread.sleep(100)
            }
            error("Unable to perform action on $label")
        }
        fun waitVisible(label: String) {
            repeat(40) {
                instrumentation.waitForIdleSync()
                val node = locate(label)
                if (node != null) { node.recycle(); return }
                Thread.sleep(100)
            }
            error("Unable to find $label")
        }
        try {
            val name = "record-form-fixture"
            val modeLabel = context.getString(R.string.record_mode_direct)
            val rawModeLabel = context.getString(R.string.record_raw_mode)
            val closeLabel = context.getString(R.string.test_report_close)
            act(context.getString(R.string.record_case_name), AccessibilityNodeInfo.ACTION_SET_TEXT, name)
            act(context.getString(R.string.target_app_label))
            act(context.getString(R.string.record_target_search), AccessibilityNodeInfo.ACTION_SET_TEXT, "com.alipay.pi.test")
            act("com.alipay.pi.test")
            act(modeLabel)
            act(context.getString(R.string.record_setup_local_adb))
            waitVisible(context.getString(R.string.live_local_pair_port))
            act(closeLabel)
            act(modeLabel)
            waitVisible(rawModeLabel)
            val beforeMode = requireNotNull(locate(rawModeLabel))
            try { assertFalse("Setup must not enable touch recording", beforeMode.isChecked) } finally { beforeMode.recycle() }
            act(rawModeLabel)
            act(context.getString(R.string.record_setup_local_adb), scroll = true)
            waitVisible(context.getString(R.string.live_local_pair_port))
            act(closeLabel)
            waitVisible(name)
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val target = context.packageManager.queryIntentActivities(launcher, 0).first { it.activityInfo.packageName == "com.alipay.pi.test" }
            waitVisible(target.loadLabel(context.packageManager).toString())
            act(modeLabel)
            waitVisible(rawModeLabel)
            val mode = requireNotNull(locate(rawModeLabel))
            try { assertTrue("Touch recording mode must remain enabled", mode.isChecked) } finally { mode.recycle() }
            act(closeLabel)
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
}
