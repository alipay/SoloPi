package com.alipay.pi.testing

import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LivePeerTreeSafetyInstrumentedTest {
    @Test fun treeRejectsEditableContentEvenWhenActivityRemainsTheSame() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        fun checkTree(editable: Boolean) {
            val intent = Intent().setClassName("com.alipay.pi.test", LivePeerEditableFixtureActivity::class.java.name)
                .putExtra("editable", editable).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            instrumentation.targetContext.startActivity(intent)
            try {
                var result: Boolean? = null
                repeat(40) {
                    val root = automation.rootInActiveWindow
                    if (root?.packageName?.toString() == "com.alipay.pi.test") {
                        try { result = RawTouchWindowSafety.treePermits(root, "com.alipay.pi.test", root.windowId) }
                        finally { root.recycle() }
                        if (result == !editable) return
                    } else root?.recycle()
                    SystemClock.sleep(100)
                }
                fail("Expected editable=$editable, observed result=$result")
            } finally {
                val active = automation.rootInActiveWindow
                try { if (active?.packageName?.toString() == "com.alipay.pi.test") automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK) }
                finally { active?.recycle() }
                for (attempt in 0 until 30) {
                    val root = automation.rootInActiveWindow
                    val stillOpen = try { root?.packageName?.toString() == "com.alipay.pi.test" } finally { root?.recycle() }
                    if (!stillOpen) break
                    SystemClock.sleep(100)
                }
            }
        }
        checkTree(false)
        checkTree(true)
    }
}
