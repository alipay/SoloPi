package com.alipay.pi.testing

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ManualTimingTreeSafetyInstrumentedTest {
    @Test fun plainEditorOnlyAllowsUnfocusedNonOverlappingGesture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        fun launch(password: Boolean): AccessibilityNodeInfo {
            instrumentation.targetContext.startActivity(Intent().setClassName("com.alipay.pi.test", LivePeerEditableFixtureActivity::class.java.name)
                .putExtra("editable", true).putExtra("focus_button", true).putExtra("password", password)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            SystemClock.sleep(600)
            repeat(50) {
                val root = automation.rootInActiveWindow
                if (root?.packageName?.toString() == "com.alipay.pi.test" && root.findAccessibilityNodeInfosByText("Synthetic action").isNotEmpty()) return root
                root?.recycle(); SystemClock.sleep(100)
            }
            error("Fixture unavailable")
        }
        fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isEditable) return AccessibilityNodeInfo.obtain(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = try { findEditable(child) } finally { child.recycle() }
                if (found != null) return found
            }
            return null
        }
        var root = launch(false)
        try {
            val button = root.findAccessibilityNodeInfosByText("Synthetic action").first()
            val input = requireNotNull(findEditable(root))
            val buttonBounds = Rect().also(button::getBoundsInScreen)
            val inputBounds = Rect().also(input::getBoundsInScreen)
            val outside = listOf(RawTouchParser.Point(buttonBounds.centerX(), buttonBounds.centerY()))
            val inside = listOf(RawTouchParser.Point(inputBounds.centerX(), inputBounds.centerY()))
            assertFalse(RawTouchWindowSafety.treePermits(root, "com.alipay.pi.test", root.windowId))
            assertTrue(RawTouchWindowSafety.manualTimingTreePermits(root, "com.alipay.pi.test", root.windowId, outside))
            assertFalse(RawTouchWindowSafety.manualTimingTreePermits(root, "com.alipay.pi.test", root.windowId, inside))
            assertFalse(RawTouchWindowSafety.manualTimingTreePermits(root, "com.alipay.pi.test", root.windowId,
                listOf(RawTouchParser.Point(inputBounds.centerX(), inputBounds.top - 1), RawTouchParser.Point(inputBounds.centerX(), inputBounds.bottom))))
            assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
            assertTrue(input.refresh() && input.isFocused)
            assertFalse(RawTouchWindowSafety.manualTimingTreePermits(root, "com.alipay.pi.test", root.windowId, outside))
            button.recycle(); input.recycle(); root.recycle()
            root = requireNotNull(automation.rootInActiveWindow)
            assertFalse(RawTouchWindowSafety.manualTimingTreePermits(root, "com.alipay.pi.test", root.windowId, outside))
        } finally {
            root.recycle()
            automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
        root = launch(true)
        try {
            val button = root.findAccessibilityNodeInfosByText("Synthetic action").first()
            val bounds = Rect().also(button::getBoundsInScreen)
            button.recycle()
            assertFalse(RawTouchWindowSafety.manualTimingTreePermits(root, "com.alipay.pi.test", root.windowId,
                listOf(RawTouchParser.Point(bounds.centerX(), bounds.centerY()))))
        } finally {
            root.recycle()
            automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            SystemClock.sleep(300)
        }
    }
}
