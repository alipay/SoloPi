package com.alipay.pi.workflow.agent

import android.hardware.display.DisplayManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.display.SecondaryDisplaySession
import com.alipay.pi.testing.TestOperationGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentResourceLeaseInstrumentedTest {
    @Test fun cancelledSessionKeepsDeviceLeaseUntilRealDisplayIsRemoved() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("secondaryAdbPort")).toInt()
        val adb = AdbManager(context)
        var display: SecondaryDisplaySession? = null
        try {
            adb.connect("127.0.0.1", port)
            assertTrue(adb.connectionState.value is AdbConnectionState.Connected)
            val gate = TestOperationGate()
            val state = AgentSessionState(object : AgentLease {
                override fun acquire(owner: String) = gate.tryStartAgent(owner)
                override fun held(owner: String) = gate.isAgentOwner(owner)
                override fun release(owner: String) = gate.finishAgent(owner)
            }, object : AgentClock {
                override fun elapsedMs() = SystemClock.elapsedRealtime()
                override fun wallMs() = System.currentTimeMillis()
            })
            val token = "instrumented-owner-1234567890"
            val ticket = state.start(token, AgentSessionConfig(10, 60_000, 30_000, 3, 3)).value!!
            assertTrue(state.attachResource(ticket, AgentSessionResource { display?.release() ?: true }))
            val created = SecondaryDisplayManager(context, adb).start().getOrThrow()
            display = created
            val displayId = created.displayId
            val displays = context.getSystemService(DisplayManager::class.java)
            assertNotNull(displays.getDisplay(displayId))
            state.mutate(ticket.sessionId, token, "cancel")
            assertNull(state.claimAutomaticResourceCleanup())
            assertFalse(gate.tryStartExecution())
            assertEquals("terminal_session", state.finishObservation(ticket, null, "cancelled", true).error)
            val cleanup = state.claimAutomaticResourceCleanup()!!
            assertFalse(gate.tryStartExecution())
            assertTrue(cleanup.resource.release())
            assertNull(displays.getDisplay(displayId))
            assertFalse(gate.tryStartExecution())
            assertTrue(state.finishResourceCleanup(cleanup, true))
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally {
            display?.release()
            adb.disconnect()
        }
    }
}
