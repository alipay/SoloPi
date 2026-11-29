package com.alipay.pi.testing

import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Requires a disposable emulator, local ADB bridge and externally controlled virtual touch device. */
@RunWith(AndroidJUnit4::class)
class RawTouchStreamRegressionInstrumentedTest {
    @Test fun readsVirtualSingleFingerGestureThroughLocalAdb() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableRawRecording") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val adb = AdbManager(app)
        var stream: RawTouchEventStream? = null
        try {
            adb.connect("127.0.0.1", port)
            assertTrue("Local ADB must be connected", adb.isLocalConnected)
            val device = (RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found)?.device
                ?: error("A unique supported virtual input device is required")
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
            val rotation = display.rotation
            val mapper = RawTouchCoordinateProbe.discover(adb, device, metrics.widthPixels, metrics.heightPixels, rotation)
                ?: error("Input mapping unavailable")
            val result = CompletableDeferred<RawTouchParser.Gesture>()
            stream = RawTouchEventStream.open(adb, device,
                if (rotation % 2 == 0) metrics.widthPixels else metrics.heightPixels,
                if (rotation % 2 == 0) metrics.heightPixels else metrics.widthPixels,
                rotation, mapper, onGesture = { result.complete(it) })
            InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("rawTouchStream", "READY") })
            val gesture = withTimeout(20_000) { result.await() }
            assertTrue("Expected a multi-point single-finger path", gesture.points.size >= 2)
            assertTrue(gesture.durationMs > 0)
        } finally {
            stream?.close()
            adb.disconnect()
        }
    }
}
