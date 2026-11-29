package com.alipay.pi.testing

import android.content.Context
import android.content.ComponentName
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.service.adb.AdbManager
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/** Run explicitly with -e livePeer HOST:PORT and a disposable target fixture on the peer. */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LiveInputPeerInstrumentedTest {
    @Test fun healthyPeerCancelsWhenAnotherPeerFails() {
        val address = InstrumentationRegistry.getArguments().getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val real = LiveInputPeerFactory(context, AdbManager(context)).connect(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        val down = java.util.concurrent.CountDownLatch(1)
        val stopped = java.util.concurrent.CountDownLatch(1)
        val failed = java.util.concurrent.CountDownLatch(1)
        val confirmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val healthy = object : LiveTouchPeer {
            override val display = real.display
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) {
                real.send(action, x, y)
                if (action == LiveInputSession.Action.DOWN) down.countDown()
            }
            override fun checkActivity(digest: String) = real.checkActivity(digest)
            override fun ping() = real.ping()
            override fun stop(): Boolean = real.stop().also { confirmed.set(it); stopped.countDown() }
            override fun close() = real.close()
        }
        val broken = object : LiveTouchPeer {
            override val display = real.display
            override fun send(action: LiveInputSession.Action, x: Int, y: Int) {
                if (action == LiveInputSession.Action.MOVE) error("fixture peer disconnected")
            }
            override fun checkActivity(digest: String) { }
            override fun ping() { }
            override fun stop() = false
            override fun close() { }
        }
        val fanout = LiveTouchFanout(real.display, listOf(healthy, broken)) { failed.countDown() }
        try {
            assertTrue(fanout.checkActivity(fixtureActivityDigest()))
            val x = real.display.width / 2; val y = real.display.height / 2
            assertTrue(fanout.offer(LiveTouchParser.Event.Down(x, y, 1)))
            assertTrue(down.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(fanout.offer(LiveTouchParser.Event.Move(x, y + 10, 2)))
            assertTrue(failed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(confirmed.get())
            assertFalse(fanout.cancelAndWait(1_000))
        } finally { fanout.close(); real.close() }
    }

    private fun fixtureActivityDigest(): String = LiveForegroundActivity.digest(
        ComponentName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity").flattenToString()
    )
    @Test fun establishesPeerAndInjectsOrderedTouch() {
        val address = InstrumentationRegistry.getArguments().getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        // The production ADB manager initializes the controller's persistent ADB identity.
        val factory = LiveInputPeerFactory(context, AdbManager(context))
        val peer = factory.connect(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        try {
            peer.checkActivity(fixtureActivityDigest())
            val x = peer.display.width / 2
            val startY = peer.display.height * 2 / 3
            val endY = peer.display.height / 2
            peer.send(LiveInputSession.Action.DOWN, x, startY)
            peer.send(LiveInputSession.Action.MOVE, x, endY)
            peer.send(LiveInputSession.Action.UP, x, endY)
            assertTrue(peer.stop())
        } finally { peer.close() }
    }

    @Test fun zzClosingPeerDuringTouchClosesTheRemoteStream() {
        val address = InstrumentationRegistry.getArguments().getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val peer = LiveInputPeerFactory(context, AdbManager(context)).connect(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        peer.checkActivity(fixtureActivityDigest())
        peer.send(LiveInputSession.Action.DOWN, peer.display.width / 2, peer.display.height / 2)
        peer.close()
    }

    @Test fun stoppingPeerDuringTouchAcknowledgesCancellation() {
        val address = InstrumentationRegistry.getArguments().getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val peer = LiveInputPeerFactory(context, AdbManager(context)).connect(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        try {
            peer.checkActivity(fixtureActivityDigest())
            peer.send(LiveInputSession.Action.DOWN, peer.display.width / 2, peer.display.height / 2)
            assertTrue(peer.stop())
        } finally { peer.close() }
    }

    @Test fun rejectsMismatchedControllerApk() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("expectMismatch") == "true")
        val address = arguments.getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = LiveInputPeerFactory(context, AdbManager(context))
        try {
            factory.connect(AdbEndpoint.parse(address!!), "com.alipay.pi.test").close()
            fail("A different peer controller must be rejected")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message?.contains("APK differs") == true)
        }
    }

    @Test fun rejectsPeerWithDifferentForegroundApp() {
        val address = InstrumentationRegistry.getArguments().getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = LiveInputPeerFactory(context, AdbManager(context))
        try {
            factory.connect(AdbEndpoint.parse(address!!), "com.android.settings").close()
            fail("A peer with a different foreground app must be rejected")
        } catch (_: Exception) { }
    }

    @Test fun rejectsDifferentActivityInSamePeerPackageBeforeDown() {
        val address = InstrumentationRegistry.getArguments().getString("livePeer")
        assumeTrue(!address.isNullOrBlank())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val peer = LiveInputPeerFactory(context, AdbManager(context)).connect(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        val otherActivity = LiveForegroundActivity.digest(
            ComponentName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity").flattenToString()
        )
        try {
            peer.checkActivity(otherActivity)
            fail("A different Activity in the same app must be rejected")
        } catch (_: Exception) {
            // The remote helper rejects the check before any DOWN is sent.
        } finally { peer.close() }
    }

    @Test fun activityChangeDuringContactCancelsPeerTouch() {
        val args = InstrumentationRegistry.getArguments()
        val address = args.getString("livePeer")
        assumeTrue(!address.isNullOrBlank() && args.getString("switchPeerActivity") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val peer = LiveInputPeerFactory(context, AdbManager(context)).connect(AdbEndpoint.parse(address!!), "com.alipay.pi.test")
        try {
            peer.checkActivity(fixtureActivityDigest())
            peer.send(LiveInputSession.Action.DOWN, peer.display.width / 2, peer.display.height / 2)
            Log.i("LivePeerGuardFixture", "DOWN_SENT")
            Thread.sleep(3_000)
            try {
                peer.send(LiveInputSession.Action.MOVE, peer.display.width / 2, peer.display.height / 2)
                fail("Activity changed during contact but peer accepted input")
            } catch (_: Exception) { }
        } finally { peer.close() }
    }
}
