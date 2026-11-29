package com.alipay.pi.testing

import android.content.Context
import android.app.ActivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs only when the driver explicitly opts a disposable device into stress testing. */
@RunWith(AndroidJUnit4::class)
class StressSessionServiceInstrumentedTest {
    @Test fun conflictingAndStaleCommandsCannotReplaceOrStopTheOwner() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableStress") == "1")
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val gate = PerformanceStressService.gate
        assertNull("Test requires an idle service", gate.current())
        val config = PerformanceStressConfig(0, 0, 1, 20)
        try {
            val first = gate.reserve("first")!!
            PerformanceStressService.startReserved(context, config, first)
            await { serviceRunning(context) }
            assertNull(gate.reserve("other"))
            assertNull(gate.requestStop("other"))
            assertTrue(serviceRunning(context))
            PerformanceStressService.stopReserved(context, gate.requestStop("first")!!)
            await { gate.current() == null && !serviceRunning(context) }
            val second = gate.reserve("second")!!
            PerformanceStressService.startReserved(context, config, second)
            await { serviceRunning(context) }
            assertThrows(IllegalStateException::class.java) { PerformanceStressService.stopReserved(context, first) }
            assertNull(gate.requestStop("first"))
            assertTrue(serviceRunning(context))
            PerformanceStressService.stopReserved(context, gate.requestStop("second")!!)
            await { gate.current() == null && !serviceRunning(context) }
        } finally {
            gate.requestStop()?.let { runCatching { PerformanceStressService.stopReserved(context, it) } }
            await { gate.current() == null && !serviceRunning(context) }
        }
    }

    @Test fun stopWhileStartIsQueuedReleasesTheReservation() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableStress") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val gate = PerformanceStressService.gate
        assertNull("Test requires an idle service", gate.current())
        try {
            repeat(4) { index ->
                val lease = gate.reserve("queued-$index")!!
                PerformanceStressService.startReserved(context, PerformanceStressConfig(0, 0, 1, 20), lease)
                PerformanceStressService.stopReserved(context, gate.requestStop(lease.sessionId)!!)
                await { gate.current() == null && !serviceRunning(context) }
            }
        } finally {
            gate.requestStop()?.let { runCatching { PerformanceStressService.stopReserved(context, it) } }
            await { gate.current() == null && !serviceRunning(context) }
        }
    }

    private suspend fun await(condition: () -> Boolean) {
        repeat(100) { if (condition()) return; delay(100) }
        fail("Stress service did not reach the expected state")
    }

    @Suppress("DEPRECATION")
    private fun serviceRunning(context: Context): Boolean =
        context.getSystemService(ActivityManager::class.java).getRunningServices(100)
            .any { it.service.className == PerformanceStressService::class.java.name }
}
