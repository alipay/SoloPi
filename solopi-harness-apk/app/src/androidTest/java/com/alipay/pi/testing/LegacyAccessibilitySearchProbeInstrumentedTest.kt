package com.alipay.pi.testing

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.QwenPawApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in diagnostic only: it does not establish a generic action acknowledgement. */
@RunWith(AndroidJUnit4::class)
class LegacyAccessibilitySearchProbeInstrumentedTest {
    @Test fun searchActionThenReadOnSameConnection() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableSearchFence") == "1" && Build.VERSION.SDK_INT >= 33)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as QwenPawApplication
        app.adbManager.disconnect()
        assertFalse(app.adbManager.isLocalConnected)
        val service = withTimeout(20_000) {
            while (AccessibilityCoreService.instance == null) delay(100)
            requireNotNull(AccessibilityCoreService.instance)
        }
        val oldFlag = withContext(Dispatchers.Main) {
            val info = service.serviceInfo
            val enabled = info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
            service.serviceInfo = info
            enabled
        }
        try {
            for (rejectAction in listOf(false, true)) {
            val oldEpoch = service.inputSessionEpoch.get()
            val expectedDescription = if (rejectAction) "legacy-unicode-field-reject" else "legacy-unicode-field"
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("legacy_unicode_input_fixture", false).putExtra("legacy_editor_action", EditorInfo.IME_ACTION_SEARCH)
                .putExtra("legacy_reject_editor_action", rejectAction)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            withTimeout(15_000) {
                while (true) {
                    val root = service.rootInActiveWindow
                    val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    val ready = focused?.contentDescription?.toString() == expectedDescription
                    if (!ready) {
                        fun target(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                            node ?: return null
                            if (node.contentDescription?.toString() == expectedDescription) return AccessibilityNodeInfo.obtain(node)
                            for (i in 0 until node.childCount) {
                                val child = node.getChild(i) ?: continue
                                try { target(child)?.let { return it } } finally { child.recycle() }
                            }
                            return null
                        }
                        val node = target(root)
                        try { node?.performAction(AccessibilityNodeInfo.ACTION_FOCUS); node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                        finally { node?.recycle() }
                    }
                    focused?.recycle(); root?.recycle()
                    if (ready) break
                    delay(100)
                }
            }
            val input = withTimeout(15_000) {
                while (true) {
                    val method = service.inputMethod
                    if ((!rejectAction || service.inputSessionEpoch.get() != oldEpoch) && method?.currentInputStarted == true && method.currentInputEditorInfo?.packageName == "com.alipay.pi.test" &&
                        method.currentInputConnection != null) return@withTimeout method
                    delay(100)
                }
                error("unreachable")
            }
            val editor = requireNotNull(input.currentInputEditorInfo)
            assertEquals(EditorInfo.IME_ACTION_SEARCH, editor.imeOptions and EditorInfo.IME_MASK_ACTION)
            val connection = requireNotNull(input.currentInputConnection)
            val before = withContext(Dispatchers.IO) { connection.getSurroundingText(100, 100, 0) }
            assertEquals("before", before?.text?.toString())
            withTimeout(5_000) {
                while (app.adbManager.isLocalConnected) {
                    app.adbManager.disconnect()
                    delay(100)
                }
            }
            assertFalse(app.adbManager.isLocalConnected)
            withContext(Dispatchers.IO) { connection.performEditorAction(EditorInfo.IME_ACTION_SEARCH) }
            val after = withContext(Dispatchers.IO) { connection.getSurroundingText(100, 100, 0) }
            assertNotNull("The same connection should answer after the action in this fixture", after)
            withTimeout(10_000) {
                while (true) {
                    val root = service.rootInActiveWindow
                    val expected = if (rejectAction) "editor-action:rejected" else "editor-action:${EditorInfo.IME_ACTION_SEARCH}"
                    val nodes = root?.findAccessibilityNodeInfosByText(expected).orEmpty()
                    val found = nodes.isNotEmpty()
                    nodes.forEach { it.recycle() }; root?.recycle()
                    if (found) break
                    delay(100)
                }
            }
            assertTrue(service === AccessibilityCoreService.instance)
            }
        } finally {
            withContext(Dispatchers.Main) {
                service.serviceInfo?.let { info ->
                    info.flags = if (oldFlag) info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                        else info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR.inv()
                    service.serviceInfo = info
                }
            }
        }
    }
}
