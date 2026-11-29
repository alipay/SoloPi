package com.alipay.pi.service.accessibility

import android.app.UiAutomation
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises real Android gesture cancellation on an explicitly enabled test device. */
@RunWith(AndroidJUnit4::class)
class GestureOutcomeInstrumentedTest {
    @Test fun unequalSegmentsCompleteAsOneContinuousGesture() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val deadline = android.os.SystemClock.uptimeMillis() + 15_000
        while (!AccessibilityCoreService.isRunning() && android.os.SystemClock.uptimeMillis() < deadline) Thread.sleep(100)
        assumeTrue("Accessibility service must be enabled on the disposable device", AccessibilityCoreService.isRunning())
        automation.executeShellCommand("am start -n ${instrumentation.context.packageName}/com.alipay.pi.service.accessibility.ScrollFixtureActivity --ez log_synthetic_gesture_timing true").close()
        instrumentation.waitForIdleSync()
        val done = CountDownLatch(1)
        var result: GestureController.GestureOutcome? = null
        instrumentation.runOnMainSync {
            GestureController().segmentedGestureWithOutcome(
                listOf(android.graphics.PointF(500f, 1400f), android.graphics.PointF(500f, 1300f), android.graphics.PointF(500f, 700f)),
                1000L, { true }, { result = it; done.countDown() }
            )
        }
        assertTrue(done.await(8, TimeUnit.SECONDS))
        assertEquals(GestureController.GestureOutcome.COMPLETED, result)
    }

    @Test fun supersededGestureReportsInterruptionRatherThanRejection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val deadline = android.os.SystemClock.uptimeMillis() + 15_000
        while (!AccessibilityCoreService.isRunning() && android.os.SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(100)
        }
        assumeTrue("Accessibility service must be enabled on the disposable device", AccessibilityCoreService.isRunning())
        automation.executeShellCommand("am start -n ${instrumentation.context.packageName}/com.alipay.pi.service.accessibility.ScrollFixtureActivity").close()
        instrumentation.waitForIdleSync()
        val controller = GestureController()
        val firstDone = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        var first: GestureController.GestureOutcome? = null
        var second: GestureController.GestureOutcome? = null
        instrumentation.runOnMainSync {
            controller.longClickWithOutcome(500, 700, 5_000, { first = it; firstDone.countDown() })
        }
        Thread.sleep(700)
        instrumentation.runOnMainSync {
            controller.clickWithOutcome(200, 700, { second = it; secondDone.countDown() })
        }
        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        assertTrue(secondDone.await(5, TimeUnit.SECONDS))
        assertEquals(GestureController.GestureOutcome.INTERRUPTED, first)
        assertEquals(GestureController.GestureOutcome.COMPLETED, second)
    }
}
