package com.alipay.pi.service.display

import android.app.Activity
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

class PendingIntentFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "secondary-pending-intent-fixture" })
    }
}

/** Observes Android behavior only; the token is created by the isolated target app. */
@RunWith(AndroidJUnit4::class)
class PendingIntentDisplayInstrumentedTest {
    @Test fun activityPendingIntentTargetsSecondaryDisplayWithoutChangingMainWindow() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = AccessibilityCoreService.instance
        assumeTrue("SoloPi accessibility service must be connected", service != null)
        val app = instrumentation.targetContext.applicationContext
        val testContext = instrumentation.context
        val mainBefore = requireNotNull(service).getActiveWindowRoot(Display.DEFAULT_DISPLAY)
        val mainPackage = try { mainBefore?.packageName?.toString() } finally { mainBefore?.recycle() }
        assertNotNull("Primary display must have an observable window", mainPackage)
        val adb = AdbManager(app)
        try {
            adb.connect()
            assertTrue("A paired internal ADB connection is required", adb.connectionState.value is AdbConnectionState.Connected)
            val session = SecondaryDisplayManager(app, adb).start().getOrThrow()
            try {
                val intent = Intent(testContext, PendingIntentFixtureActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                val pending = PendingIntent.getActivity(app, 1801, intent,
                    PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                try {
                    assertTrue("Fixture must use an activity PendingIntent", pending.isActivity)
                    assertEquals(app.packageName, pending.creatorPackage)
                    val options = ActivityOptions.makeBasic().setLaunchDisplayId(session.displayId)
                    if (android.os.Build.VERSION.SDK_INT >= 34) {
                        options.pendingIntentBackgroundActivityStartMode = ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    }
                    pending.send(app, 0, null, null, null, null, options.toBundle())
                    val timeout = SystemClock.uptimeMillis() + 10_000
                    var secondaryPackage: String? = null
                    while (SystemClock.uptimeMillis() < timeout && secondaryPackage != testContext.packageName) {
                        val root = service.getActiveWindowRoot(session.displayId)
                        secondaryPackage = try { root?.packageName?.toString() } finally { root?.recycle() }
                        if (secondaryPackage != testContext.packageName) SystemClock.sleep(100)
                    }
                    val mainAfter = service.getActiveWindowRoot(Display.DEFAULT_DISPLAY)
                    val mainPackageAfter = try { mainAfter?.packageName?.toString() } finally { mainAfter?.recycle() }
                    assertEquals("PendingIntent must open fixture on its requested display", testContext.packageName, secondaryPackage)
                    assertEquals("Launching the fixture must not replace the primary window", mainPackage, mainPackageAfter)
                } finally { pending.cancel() }
            } finally { session.release() }
        } finally { adb.disconnect() }
    }
}
