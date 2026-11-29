package com.alipay.pi.ui.chat

import android.app.UiAutomation
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.GestureController
import com.alipay.pi.service.accessibility.SecondaryUnseenInputFixtureActivity
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryDisplayManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Tests only the signed, isolated fixture; no third-party window is reviewed. */
@RunWith(AndroidJUnit4::class)
class SecondaryReviewInstrumentedTest {
    @Test fun staticFrameCanBeRejectedAndConfirmed() = runBlocking {
        withFixture("static-frame") { service, control, displayId, windowId, packageName ->
            val bounds = appBounds(service, displayId, windowId)
            val regions = regionsInside(bounds)
            val coordinator = SecondaryReviewCoordinator().also { it.start() }
            val details = SecondaryReviewDetails(SecondaryReviewStage.BEFORE_INPUT, "fixture contact", "fixture message")

            val rejected = async(start = CoroutineStart.UNDISPATCHED) {
                withContext(control + coordinator) {
                    requestSecondaryScreenReview(packageName, windowId, details, regions, 15_000)
                }
            }
            val first = awaitReviewRequest(coordinator, rejected)
            coordinator.respond(first.id, false)
            assertEquals(SecondaryReviewResult.DECLINED, withTimeout(10_000) { rejected.await() })
            assertNull(coordinator.request.value)

            // Android rate-limits accessibility screenshots across requests.
            delay(700)
            val confirmed = async(start = CoroutineStart.UNDISPATCHED) {
                withContext(control + coordinator) {
                    requestSecondaryScreenReview(packageName, windowId, details, regions, 15_000)
                }
            }
            try {
                val second = awaitReviewRequest(coordinator, confirmed)
                assertTrue("A new review must use a new request ID", second.id != first.id)
                coordinator.respond(second.id, true)
                assertEquals("Static frame should be reviewed using fresh screenshots",
                    SecondaryReviewResult.CONFIRMED, withTimeout(10_000) { confirmed.await() })
            } finally {
                confirmed.cancelAndJoin()
                coordinator.stop()
            }
        }
    }

    private suspend fun awaitReviewRequest(
        coordinator: SecondaryReviewCoordinator,
        result: Deferred<SecondaryReviewResult>,
    ): SecondaryReviewRequest = coroutineScope {
        val request = async { coordinator.request.filterNotNull().first() }
        try {
            withTimeout(10_000) {
                select {
                    request.onAwait { it }
                    result.onAwait { error("Review finished before presenting a request: $it") }
                }
            }
        } finally {
            request.cancelAndJoin()
        }
    }

    @Test fun regionCoveredByImeCannotBeReviewed() = runBlocking {
        withFixture("ime-target") { service, control, displayId, windowId, packageName ->
            val app = appBounds(service, displayId, windowId)
            val done = CountDownLatch(1)
            var dispatched = false
            GestureController().click(app.centerX(), app.top + 590, { accepted ->
                dispatched = accepted
                done.countDown()
            }, displayId)
            assertTrue("Fixture touch timed out", done.await(10, TimeUnit.SECONDS))
            assertTrue("Fixture touch was not dispatched", dispatched)
            val ime = waitForIme(service, displayId)
            assertNotNull("An IME window is required for the occlusion test", ime)
            val keyboard = requireNotNull(ime)
            val overlap = Rect(app)
            val draft = if (overlap.intersect(keyboard)) overlap else keyboard
            assertTrue("IME bounds must be nonempty", !draft.isEmpty)
            val title = ReviewRect(app.left + 10, app.top + 10, app.left + 30, app.top + 30)
            val regions = SecondaryReviewRegions(title, ReviewRect(draft.left, draft.top, draft.right, draft.bottom))
            val coordinator = SecondaryReviewCoordinator().also { it.start() }
            val result = withContext(control + coordinator) {
                requestSecondaryScreenReview(packageName, windowId,
                    SecondaryReviewDetails(SecondaryReviewStage.BEFORE_INPUT, "fixture contact", "fixture message"),
                    regions, 5_000)
            }
            assertEquals("Covered or out-of-window draft must fail before confirmation", SecondaryReviewResult.UNAVAILABLE, result)
            assertNull("No confirmation should be displayed for an obscured target", coordinator.request.value)
            coordinator.stop()
        }
    }

    private suspend fun withFixture(
        fixture: String,
        block: suspend (AccessibilityCoreService, DisplayControlContext, Int, Int, String) -> Unit,
    ) {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val fixturePackage = instrumentation.context.packageName
        require(fixturePackage == "${context.packageName}.test")
        require(context.packageManager.checkSignatures(context.packageName, fixturePackage) == PackageManager.SIGNATURE_MATCH)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val args = InstrumentationRegistry.getArguments()
        val wait = args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000
        val deadline = SystemClock.uptimeMillis() + wait
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service must be connected" }
        val primary = requireNotNull(focusedWindow(service, Display.DEFAULT_DISPLAY)) { "Primary focused window unavailable" }
        val adb = AdbManager(context)
        var failure: Throwable? = null
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Paired internal ADB is required", adb.connectionState.value is AdbConnectionState.Connected)
            val session = SecondaryDisplayManager(context, adb).start(SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS).getOrThrow()
            val control = DisplayControlContext { Result.success(session) }
            var taskId = -1
            var launched = false
            try {
                assertEquals("Existing fixture must not be disturbed", -1, session.fixtureTaskId())
                control.displayId()
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://$fixture"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals("Fixture launch failed", 0, control.startActivity(intent))
                val until = SystemClock.uptimeMillis() + 10_000
                var window: Pair<Int, String>? = null
                while (SystemClock.uptimeMillis() < until) {
                    taskId = session.fixtureTaskId()
                    window = focusedWindow(service, session.displayId)
                    if (taskId >= 0 && window?.second == fixturePackage) break
                    SystemClock.sleep(100)
                }
                assertTrue("Fixture task identity unavailable", taskId >= 0)
                val target = requireNotNull(window) { "Fixture window unavailable" }
                assertEquals(fixturePackage, target.second)
                waitForFixtureMarker(service, session.displayId,
                    if (fixture == "static-frame") "static-frame-ready" else "ime-target:ready")
                block(service, control, session.displayId, target.first, fixturePackage)
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                var closed = !launched
                try {
                    repeat(4) {
                        val current = session.fixtureTaskId()
                        if (current == -1) closed = true
                        else if (!closed && current == taskId && taskId >= 0) {
                            session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                            SystemClock.sleep(500)
                        }
                    }
                    closed = closed || session.fixtureTaskId() == -1
                } finally { control.close() }
                val cleanup = runCatching {
                    assertTrue("Fixture cleanup not confirmed", closed)
                    assertTrue("Display remained active", !session.valid)
                    assertEquals("Primary focus not restored", primary, focusedWindow(service, Display.DEFAULT_DISPLAY))
                }.exceptionOrNull()
                if (cleanup != null) {
                    if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
                }
            }
        } finally {
            adb.disconnect()
            // Keep the automation object alive until all fixture cleanup is complete.
            assertNotNull(automation)
        }
    }

    private fun focusedWindow(service: AccessibilityCoreService, displayId: Int): Pair<Int, String>? {
        val window = service.windowsOnAllDisplays[displayId].orEmpty()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }.singleOrNull() ?: return null
        val root = window.root ?: return null
        return try { root.packageName?.toString()?.let { window.id to it } }
        finally { @Suppress("DEPRECATION") root.recycle() }
    }

    private fun appBounds(service: AccessibilityCoreService, displayId: Int, windowId: Int): Rect {
        val window = service.windowsOnAllDisplays[displayId].orEmpty().single {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.id == windowId
        }
        return Rect().also(window::getBoundsInScreen).also {
            assertTrue("Fixture window is too small: $it", it.width() > 100 && it.height() > 1_000)
        }
    }

    private fun regionsInside(app: Rect): SecondaryReviewRegions = SecondaryReviewRegions(
        ReviewRect(app.left + 10, app.top + 150, app.left + 90, app.top + 220),
        ReviewRect(app.left + 10, app.top + 500, app.left + 90, app.top + 570),
    )

    private fun waitForIme(service: AccessibilityCoreService, displayId: Int): Rect? {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            val windows = service.windowsOnAllDisplays[displayId].orEmpty()
                .filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val window = windows.singleOrNull()
            if (window != null) {
                val bounds = Rect().also(window::getBoundsInScreen)
                if (!bounds.isEmpty) return bounds
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return null
    }

    private fun waitForFixtureMarker(service: AccessibilityCoreService, displayId: Int, marker: String) {
        fun contains(node: AccessibilityNodeInfo): Boolean {
            if (node.contentDescription?.toString() == marker) return true
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                val found = try { contains(child) } finally { @Suppress("DEPRECATION") child.recycle() }
                if (found) return true
            }
            return false
        }
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            val root = service.getActiveWindowRoot(displayId)
            val found = try { root?.let(::contains) == true } finally { @Suppress("DEPRECATION") root?.recycle() }
            if (found) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Fixture did not become ready: $marker")
    }
}
