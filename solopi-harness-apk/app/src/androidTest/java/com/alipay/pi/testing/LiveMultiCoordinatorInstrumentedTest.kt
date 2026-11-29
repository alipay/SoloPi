package com.alipay.pi.testing

import android.app.UiAutomation
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.debug.LiveControlTestEntryPoint
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.skill.ToolCall
import com.google.gson.JsonObject
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Driver provides a synthetic protocol-B touchscreen and observes device events on the peer. */
@RunWith(AndroidJUnit4::class)
class LiveMultiCoordinatorInstrumentedTest {
    @Test fun stopKeepsGateUntilStartupActuallyFinishes() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLiveGate") == "1")
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = EntryPointAccessors.fromApplication(app, LiveControlTestEntryPoint::class.java).coordinator()
        val gate = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).gate()
        val sessionClass = Class.forName("com.alipay.pi.testing.LiveControlCoordinator\$Session")
        val session = sessionClass.getDeclaredConstructor(String::class.java, List::class.java).apply { isAccessible = true }
            .newInstance("com.alipay.pi.test", emptyList<AdbEndpoint>())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val startup = CoroutineScope(Dispatchers.Default).launch {
            withContext(NonCancellable) { entered.complete(Unit); release.await() }
        }
        withTimeout(5_000) { entered.await() }
        sessionClass.getDeclaredField("startup").apply { isAccessible = true }.set(session, startup)
        assertTrue(gate.tryStartLiveControl())
        coordinator.javaClass.getDeclaredField("current").apply { isAccessible = true }.set(coordinator, session)
        try {
            coordinator.stop()
            delay(300)
            assertTrue("Gate must remain held while startup is blocked", gate.isLiveControlActive())
            assertTrue(!gate.tryStartAgent("startup-test"))
            release.complete(Unit)
            withTimeout(10_000) { while (gate.isLiveControlActive()) delay(100) }
            assertTrue(gate.tryStartAgent("startup-test"))
            assertTrue(gate.finishAgent("startup-test"))
        } finally { release.complete(Unit); startup.join(); coordinator.stop() }
        Unit
    }

    @Test fun stoppedSessionCannotSubmitLateTargetLaunch() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLiveGate") == "1")
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = EntryPointAccessors.fromApplication(app, LiveControlTestEntryPoint::class.java).coordinator()
        val gate = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).gate()
        val sessionClass = Class.forName("com.alipay.pi.testing.LiveControlCoordinator\$Session")
        val constructor = sessionClass.getDeclaredConstructor(String::class.java, List::class.java).apply { isAccessible = true }
        val session = constructor.newInstance("com.alipay.pi.test", emptyList<AdbEndpoint>())
        val current = coordinator.javaClass.getDeclaredField("current").apply { isAccessible = true }
        val launch = coordinator.javaClass.getDeclaredMethod("launchTarget", sessionClass).apply { isAccessible = true }
        assertTrue(gate.tryStartLiveControl())
        current.set(coordinator, session)
        try {
            coordinator.stop()
            withTimeout(10_000) { while (gate.isLiveControlActive()) delay(100) }
            val failure = try { launch.invoke(coordinator, session); null }
                catch (error: java.lang.reflect.InvocationTargetException) { error.cause }
            assertTrue("Stopped session must reject its pending launch", failure is kotlinx.coroutines.CancellationException)
            assertTrue(gate.tryStartAgent("late-launch-test"))
            assertTrue(gate.finishAgent("late-launch-test"))
        } finally { coordinator.stop() }
        Unit
    }

    @Test fun liveControlAndAgentShareProductionGate() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLiveGate") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = EntryPointAccessors.fromApplication(app, LiveControlTestEntryPoint::class.java).coordinator()
        val gate = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).gate()
        withTimeout(10_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
        val peer = listOf(AdbEndpoint.parse("192.0.2.1:5555"))
        assertTrue(gate.tryStartAgent("live-gate-test"))
        try {
            assertEquals(LiveControlStart.BUSY, coordinator.start("com.alipay.pi.test", peer))
        } finally { assertTrue(gate.finishAgent("live-gate-test")) }
        val pending = requireNotNull(gate.tryStartPhoneAction())
        try { assertEquals(LiveControlStart.BUSY, coordinator.start("com.alipay.pi.test", peer)) }
        finally { pending.close() }
        try {
            assertEquals(LiveControlStart.STARTED, coordinator.start("com.alipay.pi.test", peer))
            assertTrue(!gate.tryStartAgent("live-gate-test"))
            val skill = requireNotNull(EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
                .registry().getSkillById("builtin_phone_automation"))
            val blocked = skill.execute(ToolCall("live-action", "phone_press_home", JsonObject()))
            assertTrue(blocked.isError && blocked.content.contains("live control"))
        } finally {
            coordinator.stop()
            withTimeout(10_000) { while (gate.isLiveControlActive()) delay(100) }
        }
        assertTrue(gate.tryStartAgent("live-gate-test"))
        assertTrue(gate.finishAgent("live-gate-test"))
        Unit
    }

    @Test fun runsProductionCoordinatorWithVirtualTouchscreen() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableMultiCoordinator") == "1")
        val localPort = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        val peer = requireNotNull(args.getString("livePeer"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val app = ApplicationProvider.getApplicationContext<QwenPawApplication>()
        val coordinator = EntryPointAccessors.fromApplication(app, LiveControlTestEntryPoint::class.java).coordinator()
        try {
            if (args.getString("confirmedPriorPeerStopped") == "1" && coordinator.state.value.releaseConfirmed == false) {
                coordinator.acknowledgeReleaseChecked()
            }
            withTimeout(15_000) {
                while (!app.adbManager.isLocalConnected) {
                    app.adbManager.connect("127.0.0.1", localPort)
                    delay(250)
                }
            }
            withTimeout(10_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            app.startActivity(Intent().setClassName(app.packageName, "com.alipay.pi.debug.LivePreparationFixtureActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            delay(1_000)
            assertEquals(LiveControlStart.STARTED, coordinator.start("com.alipay.pi.test", listOf(AdbEndpoint.parse(peer))))
            withTimeout(20_000) { while (coordinator.state.value.phase == LiveControlPhase.STARTING) delay(100) }
            assertEquals(LiveControlPhase.PREPARING, coordinator.state.value.phase)
            instrumentation.sendStatus(1, Bundle().apply { putString("multiCoordinator", "PREPARING") })
            withTimeout(60_000) { while (coordinator.state.value.phase == LiveControlPhase.PREPARING) delay(100) }
            assertEquals(LiveControlPhase.RUNNING, coordinator.state.value.phase)
            instrumentation.sendStatus(1, Bundle().apply { putString("multiCoordinator", "RUNNING") })
            if (args.getString("expectWindowFailure") == "1") {
                withTimeout(30_000) {
                    while (coordinator.state.value.phase == LiveControlPhase.RUNNING ||
                        coordinator.state.value.phase == LiveControlPhase.STOPPING) delay(100)
                }
                assertEquals(LiveControlPhase.FAILED, coordinator.state.value.phase)
                assertTrue(coordinator.state.value.error in setOf("unsafe_or_changed_window", "session_unavailable", "window_changed"))
                assertEquals(true, coordinator.state.value.releaseConfirmed)
                return@runBlocking
            }
            delay(45_000)
            assertEquals(LiveControlPhase.RUNNING, coordinator.state.value.phase)
            coordinator.stop()
            withTimeout(10_000) { while (coordinator.state.value.phase == LiveControlPhase.STOPPING) delay(100) }
            assertEquals(LiveControlPhase.STOPPED, coordinator.state.value.phase)
            assertEquals(true, coordinator.state.value.releaseConfirmed)
        } finally { coordinator.stop(); app.adbManager.disconnect() }
    }
}
