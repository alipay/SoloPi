package com.alipay.pi.testing

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.ui.scanner.ScanCaptureActivity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in virtual-camera fixture; the host supplies a known QR poster after the page opens. */
@RunWith(AndroidJUnit4::class)
class ScanCaptureCameraInstrumentedTest {
    @Test fun manualCaptureOwnsCameraAndReturnsScannedCode() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableCamera") == "1")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, ScanCaptureActivity::class.java).putExtra(ScanCaptureActivity.EXTRA_MODE, ScanStepMode.QR_CODE.wireValue)
        val scenario = ActivityScenario.launchActivityForResult<ScanCaptureActivity>(intent)
        try {
            scenario.onActivity { activity ->
                val rejected = activity.scanWorkflow.execute(mapOf("action" to "start", "sessionId" to "fixture-conflict"), true)
                assertEquals("manual_scan_active", rejected.errorCode)
            }
            Log.i("ScanCaptureFixture", "manual_page_ready")
            val deadline = SystemClock.elapsedRealtime() + 45_000L
            while (scenario.state != Lifecycle.State.DESTROYED && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            assertEquals("Camera did not read the fixture", Lifecycle.State.DESTROYED, scenario.state)
            val result = scenario.result
            assertEquals(Activity.RESULT_OK, result.resultCode)
            assertEquals("solopi://startaction/status?type=status", result.resultData!!.getStringExtra(ScanCaptureActivity.EXTRA_CONTENT))
            assertEquals("QR_CODE", result.resultData!!.getStringExtra(ScanCaptureActivity.EXTRA_FORMAT))
        } finally { scenario.close() }
    }
}
