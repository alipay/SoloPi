package com.alipay.pi.testing

import android.content.Context
import android.content.ComponentName
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.service.adb.AdbManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit disposable-device test; the driver supplies a virtual touchscreen gesture after READY. */
@RunWith(AndroidJUnit4::class)
class LiveTouchRelayInstrumentedTest {
    @Test fun relaysLiveKernelTouchToPeer() = runBlocking {
        val address = InstrumentationRegistry.getArguments().getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adb = AdbManager(context)
        val localPort = InstrumentationRegistry.getArguments().getString("localAdbPort")?.toIntOrNull() ?: 5555
        require(localPort in 1..65535)
        adb.connect("localhost", localPort)
        assertTrue(adb.isConnected)
        val input = (RawTouchDeviceProbe.discover(adb) as RawTouchDeviceDiscovery.Result.Found).device
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
        val rotation = display.rotation
        val naturalWidth = if (rotation % 2 == 0) metrics.widthPixels else metrics.heightPixels
        val naturalHeight = if (rotation % 2 == 0) metrics.heightPixels else metrics.widthPixels
        val mapping = RawTouchCoordinateProbe.discover(adb, input, metrics.widthPixels, metrics.heightPixels, rotation)
            ?: error("Touch coordinate mapping unavailable")
        val addresses = listOfNotNull(address, InstrumentationRegistry.getArguments().getString("livePeer2"))
        val factory = LiveInputPeerFactory(context, adb)
        val peers = addresses.map { factory.connect(AdbEndpoint.parse(it), "com.alipay.pi.test") }
        val failed = AtomicBoolean(false)
        val failureSignal = CountDownLatch(1)
        val up = CountDownLatch(1)
        val fanout = LiveTouchFanout(LiveInputSession.Display(metrics.widthPixels, metrics.heightPixels, rotation), peers, { failed.set(true); failureSignal.countDown() })
        val rejectEditable = InstrumentationRegistry.getArguments().getString("expectEditableRejection") == "1"
        val activity = if (rejectEditable) "com.alipay.pi.testing.LivePeerEditableFixtureActivity" else "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity"
        val fixtureDigest = LiveForegroundActivity.digest(ComponentName("com.alipay.pi.test", activity).flattenToString())
        val stream = LiveTouchEventStream.open(adb, input, naturalWidth, naturalHeight, rotation, mapping, { event ->
            val accepted = (event !is LiveTouchParser.Event.Down || fanout.checkActivity(fixtureDigest)) && fanout.offer(event)
            if (event is LiveTouchParser.Event.Up) up.countDown()
            accepted
        }, { failed.set(true) })
        var stopped = false
        try {
            assertTrue("Peer Activity did not match", fanout.checkActivity(fixtureDigest))
            Log.i("LiveTouchRelayFixture", "READY")
            if (rejectEditable) {
                assertTrue("Peer did not reject editable page", failureSignal.await(20, TimeUnit.SECONDS))
                assertTrue(failed.get())
            } else {
                assertTrue("Driver did not deliver a complete gesture", up.await(20, TimeUnit.SECONDS))
                stream.close()
                assertFalse(failed.get())
                stopped = fanout.stopAndWait(5_000)
                assertTrue("Peer did not confirm stop", stopped)
            }
        } finally {
            stream.close()
            if (!stopped) fanout.close()
            adb.disconnect()
        }
    }
}
