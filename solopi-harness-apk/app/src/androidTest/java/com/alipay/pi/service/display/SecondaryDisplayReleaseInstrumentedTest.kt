package com.alipay.pi.service.display

import android.hardware.display.DisplayManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecondaryDisplayReleaseInstrumentedTest {
    @Test fun createFailureAndCancellationRemoveOwnedDisplayBeforeReuse() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("secondaryAdbPort")).toInt()
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.connectionState.value is AdbConnectionState.Connected)
            val displays = context.getSystemService(DisplayManager::class.java)
            var created = -1
            var calls = 0
            val createEntered = CompletableDeferred<Unit>()
            val createMayReturn = CountDownLatch(1)
            val manager = SecondaryDisplayManager(context, adb) { id ->
                created = id
                when (++calls) {
                    1 -> error("simulated reply failure after display creation")
                    2 -> throw CancellationException("simulated cancellation after display creation")
                    3 -> {
                        createEntered.complete(Unit)
                        check(createMayReturn.await(10, TimeUnit.SECONDS))
                    }
                }
            }
            assertTrue(manager.start().isFailure)
            assertTrue(created > 0)
            assertNull("Failed creation left a display", displays.getDisplay(created))
            try {
                manager.start()
                fail("Cancellation was not propagated")
            } catch (_: CancellationException) { }
            assertTrue(created > 0)
            assertNull("Cancelled creation left a display", displays.getDisplay(created))
            val creating = async(Dispatchers.Default) { manager.start() }
            createEntered.await()
            creating.cancel()
            createMayReturn.countDown()
            creating.join()
            assertNull("Coroutine cancellation left a display", displays.getDisplay(created))
            val session = manager.start().getOrThrow()
            try { assertNotNull(displays.getDisplay(session.displayId)) }
            finally { assertTrue(session.release()) }
        } finally { adb.disconnect() }
    }

    @Test fun releaseConfirmsRemovalAndAllowsAnotherSession() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("secondaryAdbPort")).toInt()
        val adb = AdbManager(context)
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.connectionState.value is AdbConnectionState.Connected)
            val manager = SecondaryDisplayManager(context, adb)
            val displays = context.getSystemService(DisplayManager::class.java)
            repeat(2) {
                val session = manager.start().getOrThrow()
                try {
                    assertNotNull(displays.getDisplay(session.displayId))
                    assertFalse(manager.start().isSuccess)
                } finally {
                    assertTrue("Display removal must be confirmed", session.release())
                }
                assertNull(displays.getDisplay(session.displayId))
                assertFalse(session.valid)
                assertTrue(session.release())
            }
        } finally { adb.disconnect() }
    }
}
