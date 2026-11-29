package com.alipay.pi.testing

import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.service.adb.AdbManager
import java.io.EOFException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in disposable-device test: synthetic protocol-B input through the production v2 pipeline. */
@RunWith(AndroidJUnit4::class)
class LiveMultiRelayInstrumentedTest {
    private class Input : LiveMultiTouchEventStream.Input {
        val lines = LinkedBlockingQueue<String>()
        override fun readLine() = lines.take().let { if (it == "EOF") throw EOFException() else it }
        override fun close() { lines.offer("EOF") }
        fun send(code: String, value: String, type: String = "EV_ABS") { lines.put("[ 1.000000] $type $code $value") }
        fun sync() = send("SYN_REPORT", "00000000", "EV_SYN")
        fun down(id: String, x: String, y: String) {
            send("ABS_MT_TRACKING_ID", id); send("ABS_MT_POSITION_X", x); send("ABS_MT_POSITION_Y", y); sync()
        }
    }

    @Test fun syntheticFramesTraverseGuardFanoutAndPeerInjection() {
        val address = InstrumentationRegistry.getArguments().getString("liveMultiPeer")
        assumeTrue("Two disposable devices and a peer bridge are required", !address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val peer = LiveInputPeerFactory(context, AdbManager(context)).connectMulti(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        val failed = AtomicBoolean(false); val prepared = CountDownLatch(1); val up = CountDownLatch(1)
        val input = Input()
        val display = LiveInputSession.Display(101, 201, peer.display.rotation)
        val fanout = LiveMultiTouchFanout(display, listOf(peer)) { failed.set(true) }
        val component = ComponentName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity")
        val guard = LiveMultiFrameGuard({ true }, { fanout.checkActivity(LiveForegroundActivity.digest(component.flattenToString())) }, {
            val accepted = fanout.offer(it)
            if (it.action == LiveMultiPointerTracker.Action.UP) up.countDown()
            accepted
        })
        val naturalWidth = if (display.rotation % 2 == 0) display.width else display.height
        val naturalHeight = if (display.rotation % 2 == 0) display.height else display.width
        val device = RawTouchDeviceDiscovery.Device("/dev/input/event3", 0..100, 0..200)
        val stream = LiveMultiTouchEventStream.create(input, device, naturalWidth, naturalHeight, display.rotation, null,
            { prepared.countDown(); true }, { frame, events -> guard.accept(frame, events, 1, 0) { true } }, { failed.set(true) })
        var stopped = false
        try {
            input.down("00000001", "00000010", "00000010")
            input.send("ABS_MT_POSITION_X", "00000020"); input.send("ABS_MT_POSITION_Y", "00000020"); input.sync()
            input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
            assertTrue(prepared.await(5, TimeUnit.SECONDS))
            input.down("00000002", "00000032", "00000064")
            input.send("ABS_MT_SLOT", "00000001"); input.down("00000003", "00000040", "00000080")
            input.send("ABS_MT_POSITION_X", "00000050"); input.sync()
            input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
            input.send("ABS_MT_SLOT", "00000000"); input.send("ABS_MT_TRACKING_ID", "ffffffff"); input.sync()
            assertTrue(up.await(10, TimeUnit.SECONDS)); stream.close()
            assertFalse(failed.get()); stopped = fanout.stopAndWait(5_000); assertTrue(stopped)
        } finally { stream.close(); if (!stopped) fanout.close() }
    }
}
