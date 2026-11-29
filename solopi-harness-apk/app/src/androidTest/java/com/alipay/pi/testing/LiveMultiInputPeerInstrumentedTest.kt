package com.alipay.pi.testing

import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.service.adb.AdbManager
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveMultiInputPeerInstrumentedTest {
    @Test fun healthyPeerCancelsWhenAnotherPeerFails() {
        val address = InstrumentationRegistry.getArguments().getString("liveMultiPeer")
        assumeTrue("Two disposable devices and a peer bridge are required", !address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val real = LiveInputPeerFactory(context, AdbManager(context)).connectMulti(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        val bothDown = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val failed = java.util.concurrent.CountDownLatch(1)
        val stopConfirmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val healthy = object : LiveMultiTouchPeer {
            override val display = real.display
            override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) {
                real.send(action, index, pointers)
                if (action == LiveMultiPointerTracker.Action.POINTER_DOWN) bothDown.countDown()
            }
            override fun checkActivity(digest: String) = real.checkActivity(digest)
            override fun ping() = real.ping()
            override fun stop(): Boolean = real.stop().also { stopConfirmed.set(it); stopped.countDown() }
            override fun close() = real.close()
        }
        val broken = object : LiveMultiTouchPeer {
            override val display = real.display
            override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) {
                if (action == LiveMultiPointerTracker.Action.MOVE) error("fixture peer disconnected")
            }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop() = false
            override fun close() { }
        }
        val fanout = LiveMultiTouchFanout(real.display, listOf(healthy, broken)) { failed.countDown() }
        try {
            val component = ComponentName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity")
            assertTrue(fanout.checkActivity(LiveForegroundActivity.digest(component.flattenToString())))
            val x = real.display.width / 2; val y = real.display.height / 2
            val first = LiveMultiPointerTracker.Pointer(0, 0, 100, x - 50, y)
            val second = LiveMultiPointerTracker.Pointer(1, 1, 200, x + 50, y)
            fun event(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) =
                LiveMultiPointerTracker.Event(action, index, pointers, 1, 2)
            assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.DOWN, 0, listOf(first))))
            assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, listOf(first, second))))
            assertTrue(bothDown.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(fanout.offer(event(LiveMultiPointerTracker.Action.MOVE, 0, listOf(first, second))))
            assertTrue(failed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(stopConfirmed.get())
            assertEquals("peer_exchange", fanout.failureReason)
            assertFalse(fanout.cancelAndWait(1_000))
        } finally { fanout.close(); real.close() }
    }

    @Test fun explicitV2PeerReceivesTwoPointerSequence() {
        val address = InstrumentationRegistry.getArguments().getString("liveMultiPeer")
        assumeTrue("Two disposable devices and a peer bridge are required", !address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val peer = LiveInputPeerFactory(context, AdbManager(context)).connectMulti(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        try {
            val component = ComponentName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity")
            peer.checkActivity(LiveForegroundActivity.digest(component.flattenToString()))
            val x = peer.display.width / 2
            val y = peer.display.height / 2
            val first = LiveMultiPointerTracker.Pointer(0, 0, 100, x - 50, y)
            val second = LiveMultiPointerTracker.Pointer(1, 1, 200, x + 50, y)
            peer.send(LiveMultiPointerTracker.Action.DOWN, 0, listOf(first))
            peer.send(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, listOf(first, second))
            val moved = listOf(first.copy(x = x - 70), second.copy(x = x + 70))
            peer.send(LiveMultiPointerTracker.Action.MOVE, 0, moved)
            peer.send(LiveMultiPointerTracker.Action.POINTER_UP, 0, moved)
            peer.send(LiveMultiPointerTracker.Action.UP, 0, listOf(moved[1]))
            assertTrue(peer.stop())
        } finally { peer.close() }
    }
}
