package com.alipay.pi.service.accessibility

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Display
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayManager
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

class SecondaryDisplayInputFixtureActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val field = EditText(this).apply {
            contentDescription = "secondary-input-fixture"
            isSingleLine = true
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    view.contentDescription = "secondary-input-fixture-touched"
                }
                false
            }
        }
        val layout = FrameLayout(this)
        val params = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
        params.topMargin = 500
        layout.addView(field, params)
        setContentView(layout)
    }
}

@RunWith(AndroidJUnit4::class)
class SecondaryDisplayInputInstrumentedTest {
    @Test fun focusedSecondaryInputAcceptsEnglishAndChinese() = runBlocking {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val waitMillis = args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000
        val deadline = SystemClock.uptimeMillis() + waitMillis
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = AccessibilityCoreService.instance
        assertTrue("SoloPi accessibility service must be connected", service != null)
        val context = instrumentation.targetContext.applicationContext
        val adb = AdbManager(context)
        val host = args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST
        val port = args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT
        try {
            adb.connect(host, port)
            assertTrue("Test requires a paired internal ADB connection", adb.connectionState.value is AdbConnectionState.Connected)
            val mainPackage = service?.getActiveWindowRoot(Display.DEFAULT_DISPLAY)?.let {
                try { it.packageName?.toString() } finally { it.recycle() }
            }
            val session = SecondaryDisplayManager(context, adb).start().getOrThrow()
            try {
                val intent = Intent(Intent.ACTION_MAIN).setClass(instrumentation.context, SecondaryDisplayInputFixtureActivity::class.java)
                assertEquals("Fixture activity must start on the secondary display", 0, session.startActivity(intent))
                val field = waitForFixture(requireNotNull(service), session.displayId)
                val bounds = try { android.graphics.Rect().also(field::getBoundsInScreen) } finally { field.recycle() }
                assertTrue("Fixture must be away from system bars: $bounds", bounds.top >= 400 && bounds.bottom < 2000)
                val completed = CountDownLatch(1)
                var gestureSucceeded = false
                GestureController().click(bounds.centerX(), bounds.centerY(), {
                    gestureSucceeded = it
                    completed.countDown()
                }, session.displayId)
                assertTrue("Secondary gesture callback timed out", completed.await(10, TimeUnit.SECONDS))
                assertTrue("Secondary gesture was rejected or cancelled", gestureSucceeded)
                val touched = waitForFixture(service, session.displayId, touched = true)
                val focused = try { touched.isFocused || touched.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } finally { touched.recycle() }
                assertTrue("Fixture must accept accessibility input focus", focused)
                for (text in listOf("abc123", "中文测试")) {
                    assertEquals(SecondaryTextInputResult.VERIFIED, setSecondaryFocusedText(session.displayId, text))
                }
            } finally {
                var fixtureClosed = false
                repeat(3) {
                    if (!fixtureClosed) {
                        session.pressKey(KeyEvent.KEYCODE_BACK)
                        SystemClock.sleep(500)
                        val root = service?.getActiveWindowRoot(session.displayId)
                        fixtureClosed = try { root == null || root.packageName?.toString() != instrumentation.context.packageName }
                            finally { root?.recycle() }
                    }
                }
                session.release()
                assertTrue("Fixture must close before the secondary display is released", fixtureClosed)
                val mainAfter = service?.getActiveWindowRoot(Display.DEFAULT_DISPLAY)?.let {
                    try { it.packageName?.toString() } finally { it.recycle() }
                }
                assertEquals("Primary display foreground must not change", mainPackage, mainAfter)
            }
        } finally {
            adb.disconnect()
        }
    }

    private fun waitForFixture(service: AccessibilityCoreService, displayId: Int, touched: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 10_000
        var last: android.graphics.Rect? = null
        var stable = 0
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(displayId)
            val description = if (touched) "secondary-input-fixture-touched" else "secondary-input-fixture"
            val field = root?.let { try { findFixture(it, description) } finally { it.recycle() } }
            val bounds = field?.let { android.graphics.Rect().also(it::getBoundsInScreen) }
            stable = if (bounds != null && !bounds.isEmpty && bounds == last) stable + 1 else 0
            if (stable >= 8 && field != null) return field
            field?.recycle()
            last = bounds
            SystemClock.sleep(100)
        }
        error(if (touched) "Fixture did not receive ACTION_DOWN on the secondary display" else "Fixture input was not available on the secondary display")
    }

    private fun findFixture(node: AccessibilityNodeInfo, description: String): AccessibilityNodeInfo? {
        if (node.contentDescription?.toString() == description) return AccessibilityNodeInfo.obtain(node)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = try { findFixture(child, description) } finally { child.recycle() }
            if (found != null) return found
        }
        return null
    }
}
