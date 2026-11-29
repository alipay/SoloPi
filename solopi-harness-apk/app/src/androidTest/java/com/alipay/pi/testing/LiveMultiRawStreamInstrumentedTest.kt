package com.alipay.pi.testing

import android.content.Context
import android.content.ComponentName
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.data.model.AdbEndpoint
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in test, requiring an isolated AVD and an externally controlled virtual touchscreen. */
@RunWith(AndroidJUnit4::class)
class LiveMultiRawStreamInstrumentedTest {
    @Test fun parsesCapturedIdleSlotCoordinatesOnDevice() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableSlotTrace") == "1")
        val trace = java.io.File("/data/local/tmp/solopi-slot-order-trace.txt").readLines()
        val parser = LiveMultiTouchFrameParser(
            RawTouchDeviceDiscovery.Device("/dev/input/event12", 0..1079, 0..1919), 1080, 1920, 0)
        val frames = trace.mapNotNull { parser.accept(it) }
        assertTrue("Kernel trace must not be rejected", frames.none { it == LiveMultiTouchFrameParser.Result.Failure })
        val contacts = frames.filterIsInstance<LiveMultiTouchFrameParser.Result.Complete>()
        assertEquals(3, contacts.size)
        assertTrue(contacts.first().frame.contacts.isEmpty())
        val contact = contacts[1].frame.contacts.single()
        assertEquals(400, contact.x)
        assertEquals(900, contact.y)
        assertEquals(1, contacts.last().frame.released.size)
        val single = LiveTouchParser(
            RawTouchDeviceDiscovery.Device("/dev/input/event12", 0..1079, 0..1919), 1080, 1920, 0)
        val events = trace.mapNotNull(single::accept)
        assertEquals(2, events.size)
        val down = events[0] as LiveTouchParser.Event.Down
        val up = events[1] as LiveTouchParser.Event.Up
        assertEquals(400, down.x)
        assertEquals(900, down.y)
        assertEquals(400, up.x)
        assertEquals(900, up.y)
    }

    @Test fun discoversPhysicalTouchMappingWithoutCapturingTouches() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("physicalTouchProbe") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.isLocalConnected)
            val device = (RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found)?.device
                ?: error("No unique touchscreen")
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
            val shell = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("dumpsys input")
            val dump = android.os.ParcelFileDescriptor.AutoCloseInputStream(shell).bufferedReader().use { it.readText() }
            val direct = RawTouchCoordinateMapper.parse(dump.substringBefore("Input Dispatcher State:"), device,
                android.os.Build.VERSION.SDK_INT, metrics.widthPixels, metrics.heightPixels, display.rotation)
            assertNotNull("Direct InputReader parser must accept actual geometry: device=$device display=${metrics.widthPixels}x${metrics.heightPixels} rotation=${display.rotation} api=${android.os.Build.VERSION.SDK_INT}", direct)
            val mapper = RawTouchCoordinateProbe.discover(adb, device, metrics.widthPixels, metrics.heightPixels, display.rotation)
            assertNotNull("Local ADB InputReader probe must match the actual display", mapper)
        } finally { adb.disconnect() }
    }

    @Test fun readsRealGeteventFramesFromVirtualTouchscreen() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableMultiRaw") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adb = AdbManager(context); adb.connect("127.0.0.1", port)
        assertTrue(adb.isLocalConnected)
        var stream: LiveMultiTouchEventStream? = null
        var fanout: LiveMultiTouchFanout? = null
        var stopped = false
        try {
            val device = (RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found)?.device ?: error("No unique touchscreen")
            assertEquals(RawTouchDeviceDiscovery.Protocol.TYPE_B, device.protocol)
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
            val rotation = display.rotation
            val mapper = RawTouchCoordinateProbe.discover(adb, device, metrics.widthPixels, metrics.heightPixels, rotation) ?: error("No mapping")
            val prepared = CountDownLatch(1); val up = CountDownLatch(1); val failed = AtomicBoolean(false)
            val failureStage = AtomicReference<String?>(null)
            val actions = Collections.synchronizedList(mutableListOf<LiveMultiPointerTracker.Action>())
            val peerAddress = args.getString("liveMultiPeer")
            val peer = peerAddress?.let { LiveInputPeerFactory(context, adb).connectMulti(AdbEndpoint.parse(it), "com.alipay.pi.test") }
            val relay = peer?.let { LiveMultiTouchFanout(LiveInputSession.Display(metrics.widthPixels, metrics.heightPixels, rotation), listOf(it)) { failureStage.compareAndSet(null, "peer"); failed.set(true); prepared.countDown(); up.countDown() } }
            fanout = relay
            val component = ComponentName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.LiveTouchFixtureActivity")
            val guard = relay?.let { output -> LiveMultiFrameGuard({ true },
                { output.checkActivity(LiveForegroundActivity.digest(component.flattenToString())) }, { output.offer(it) }) }
            stream = LiveMultiTouchEventStream.open(adb, device,
                if (rotation % 2 == 0) metrics.widthPixels else metrics.heightPixels,
                if (rotation % 2 == 0) metrics.heightPixels else metrics.widthPixels, rotation, mapper,
                { prepared.countDown(); true }, { frame, events ->
                    if (guard != null && !guard.accept(frame, events, 1, 0) { true }) {
                        failureStage.compareAndSet(null, "guard")
                        return@open false
                    }
                    actions.addAll(events.map { it.action })
                    if (events.any { it.action == LiveMultiPointerTracker.Action.UP }) up.countDown()
                    true
                }, { failureStage.compareAndSet(null, "input_stream"); failed.set(true); prepared.countDown(); up.countDown() })
            InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("multiRaw", "READY") })
            assertTrue("Preparation missing", prepared.await(90, TimeUnit.SECONDS))
            assertFalse("Preparation failed at ${failureStage.get()}, input=${stream.failureKind}", failed.get())
            assertTrue("Preparation leaked events", actions.isEmpty())
            InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("multiRaw", "PREPARED") })
            assertTrue("Gesture missing", up.await(90, TimeUnit.SECONDS))
            assertFalse("Failure stage=${failureStage.get()}, input=${stream.failureKind}, peer reason=${relay?.failureReason}; observed actions: $actions", failed.get())
            val transitions = actions.filter { it != LiveMultiPointerTracker.Action.MOVE }
            assertEquals(listOf(LiveMultiPointerTracker.Action.DOWN, LiveMultiPointerTracker.Action.POINTER_DOWN,
                LiveMultiPointerTracker.Action.POINTER_UP, LiveMultiPointerTracker.Action.UP), transitions)
            assertTrue("Expected at least one movement", actions.contains(LiveMultiPointerTracker.Action.MOVE))
            stream.close()
            if (relay != null) { stopped = relay.stopAndWait(5_000); assertTrue("Peer did not confirm stop", stopped) }
        } finally { stream?.close(); if (!stopped) fanout?.close(); adb.disconnect() }
    }
}
