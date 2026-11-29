package com.alipay.pi.testing

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRestrictionControllerTest {
    @Test
    fun startSchedulesRestoreBeforeDisablingAndManualStopRestoresOriginalState() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = true)
        val controller = NetworkRestrictionController(store, commands)

        val started = controller.start("com.example.target", 60)

        assertTrue(started.active)
        assertTrue(started.restoreScheduled)
        assertFalse(commands.wifiEnabled)
        assertFalse(commands.mobileDataEnabled)
        val restoreIndex = commands.commands.indexOfFirst { it.startsWith("nohup sh -c") }
        val disableIndex = commands.commands.indexOfFirst { it.contains("svc wifi disable") }
        assertTrue(restoreIndex >= 0)
        assertTrue(disableIndex > restoreIndex)
        assertTrue(
            commands.commands[restoreIndex].contains(
                "dumpsys activity services com.alipay.pi/.testing.NetworkRestrictionService"
            )
        )

        val stopped = controller.stop("manual")

        assertFalse(stopped.active)
        assertFalse(stopped.restorePending)
        assertFalse(stopped.restoreScheduled)
        assertFalse(stopped.wifiDisabled)
        assertFalse(stopped.mobileDataDisabled)
        assertEquals("verified_restored", stopped.verificationStatus)
        assertEquals("manual", stopped.stopReason)
        assertTrue(commands.wifiEnabled)
        assertTrue(commands.mobileDataEnabled)
        assertNull(store.snapshot)
    }

    @Test
    fun repeatedCleanupPreservesFirstTerminalReason() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = false)
        val controller = NetworkRestrictionController(store, commands)

        controller.start("com.example.target", 5)
        val expired = controller.stop("duration_elapsed")
        val destroyed = controller.stop("service_destroyed")

        assertEquals("duration_elapsed", expired.stopReason)
        assertEquals("duration_elapsed", destroyed.stopReason)
        assertEquals(expired.stoppedAtMs, destroyed.stoppedAtMs)
    }

    @Test
    fun newControllerRecoversPersistedTransportStateAfterProcessRestart() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = true)
        NetworkRestrictionController(store, commands).start("com.example.target", 60)

        val restarted = NetworkRestrictionController(store, commands)
        assertTrue(restarted.state.value.active)
        assertTrue(restarted.state.value.restorePending)

        val recovered = restarted.recoverIfNeeded()

        assertFalse(recovered.active)
        assertFalse(recovered.restorePending)
        assertFalse(recovered.restoreScheduled)
        assertFalse(recovered.wifiDisabled)
        assertFalse(recovered.mobileDataDisabled)
        assertEquals("verified_restored", recovered.verificationStatus)
        assertEquals("process_recovery", recovered.stopReason)
        assertTrue(commands.wifiEnabled)
        assertTrue(commands.mobileDataEnabled)
        assertNull(store.snapshot)
    }

    @Test
    fun periodicRecoveryCheckDoesNotStopARestrictionOwnedByCurrentProcess() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = true)
        val controller = NetworkRestrictionController(store, commands)
        controller.start("com.example.target", 60)

        val checked = controller.recoverIfNeeded()

        assertTrue(checked.active)
        assertFalse(checked.restorePending)
        assertNull(checked.stopReason)
        assertFalse(commands.wifiEnabled)
        assertFalse(commands.mobileDataEnabled)
        assertTrue(store.snapshot != null)
    }

    @Test
    fun disconnectedControllerFailsWithoutMutatingOrPersistingState() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = true).apply {
            isConnected = false
        }
        val controller = NetworkRestrictionController(store, commands)

        val state = controller.start("com.example.target", 60)

        assertFalse(state.active)
        assertEquals("start_failed", state.stopReason)
        assertEquals("Local ADB is not connected", state.error)
        assertTrue(commands.commands.isEmpty())
        assertNull(store.snapshot)
    }

    @Test
    fun unknownTransportStateRefusesToDisableNetworks() = runBlocking {
        for (missingWifi in listOf(true, false)) {
            val store = MemoryNetworkRestrictionStore()
            val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = true).apply {
                unknownWifiState = missingWifi
                unknownMobileState = !missingWifi
            }
            val state = NetworkRestrictionController(store, commands).start("com.example.target", 60)
            assertFalse(state.active)
            assertEquals("Network transport state could not be determined", state.error)
            assertTrue(commands.wifiEnabled)
            assertTrue(commands.mobileDataEnabled)
            assertTrue(commands.commands.none { it.contains("svc wifi disable") || it.contains("svc data disable") })
            assertNull(store.snapshot)
        }
    }

    @Test
    fun unreadableRecoveryStoreKeepsStateUnconfirmed() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = true)
        val controller = NetworkRestrictionController(store, commands)
        store.failLoad = true

        val state = controller.start("com.example.target", 60)
        assertFalse(state.active)
        assertTrue(state.restorePending)
        assertTrue(commands.commands.isEmpty())
        val stopped = controller.stop()
        assertTrue(stopped.restorePending)
        assertEquals("Network recovery record is unavailable", stopped.error)
        val recovered = controller.recoverIfNeeded()
        assertTrue(recovered.restorePending)
        assertTrue(commands.commands.isEmpty())
    }

    @Test
    fun unreadableRecoveryStoreAtStartupDoesNotLosePendingState() {
        val store = MemoryNetworkRestrictionStore().apply { failLoad = true }
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = true)
        val controller = NetworkRestrictionController(store, commands)

        assertTrue(controller.state.value.restorePending)
        assertEquals("Network recovery record is unavailable", controller.state.value.error)
        assertTrue(commands.commands.isEmpty())
    }

    @Test
    fun disconnectedStartPreservesExistingRecovery() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = false)
        val controller = NetworkRestrictionController(store, commands)
        controller.start("com.example.target", 60)
        val original = store.snapshot
        commands.isConnected = false

        val failed = controller.start("com.example.target", 60)
        assertFalse(failed.active)
        assertTrue(failed.restorePending)
        assertEquals(original, store.snapshot)

        commands.isConnected = true
        val recovered = controller.recoverIfNeeded()
        assertFalse(recovered.restorePending)
        assertEquals("verified_restored", recovered.verificationStatus)
        assertTrue(commands.wifiEnabled)
        assertNull(store.snapshot)
    }

    @Test
    fun failedPreviousRestoreRemainsPending() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = false)
        val controller = NetworkRestrictionController(store, commands)
        controller.start("com.example.target", 60)
        val original = store.snapshot
        commands.failWifiRestore = true

        val failed = controller.start("com.example.target", 60)
        assertFalse(failed.active)
        assertTrue(failed.restorePending)
        assertEquals(original, store.snapshot)
        assertFalse(commands.wifiEnabled)

        commands.failWifiRestore = false
        val recovered = controller.recoverIfNeeded()
        assertFalse(recovered.restorePending)
        assertEquals("verified_restored", recovered.verificationStatus)
        assertTrue(commands.wifiEnabled)
        assertNull(store.snapshot)
    }

    @Test
    fun failedRecordClearKeepsRecoveryPendingEvenIfMemoryWasCleared() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = false)
        val controller = NetworkRestrictionController(store, commands)
        controller.start("com.example.target", 60)
        store.failClear = true

        val first = controller.stop()
        assertTrue(commands.wifiEnabled)
        assertTrue(first.restorePending)
        assertFalse(first.verificationStatus == "verified_restored")
        assertNull(store.snapshot)

        commands.failConnectionCheck = true
        val failedStart = controller.start("com.example.target", 60)
        assertTrue(failedStart.restorePending)
        commands.failConnectionCheck = false
        store.failClear = false
        val retried = controller.stop()
        assertFalse(retried.restorePending)
        assertEquals("verified_restored", retried.verificationStatus)
    }

    @Test
    fun failedWatchdogCleanupKeepsRecoveryPendingUntilRetry() = runBlocking {
        val store = MemoryNetworkRestrictionStore()
        val commands = FakeNetworkRestrictionCommandRunner(wifiEnabled = true, mobileDataEnabled = false)
        val controller = NetworkRestrictionController(store, commands)
        controller.start("com.example.target", 60)
        val original = store.snapshot
        commands.failTokenCleanup = true

        val first = controller.stop()
        assertTrue(commands.wifiEnabled)
        assertTrue(first.restorePending)
        assertFalse(first.verificationStatus == "verified_restored")
        assertEquals(original, store.snapshot)

        commands.failTokenCleanup = false
        val retried = controller.stop()
        assertFalse(retried.restorePending)
        assertEquals("verified_restored", retried.verificationStatus)
        assertNull(store.snapshot)
    }
}

private class MemoryNetworkRestrictionStore : NetworkRestrictionStore {
    var snapshot: NetworkRestoreSnapshot? = null
    var failClear: Boolean = false
    var failLoad: Boolean = false

    override fun load(): NetworkRestoreSnapshot? {
        if (failLoad) throw IllegalStateException("test storage read failure")
        return snapshot
    }

    override fun save(snapshot: NetworkRestoreSnapshot): Boolean {
        this.snapshot = snapshot
        return true
    }

    override fun clear(): Boolean {
        snapshot = null
        return !failClear
    }
}

private class FakeNetworkRestrictionCommandRunner(
    var wifiEnabled: Boolean,
    var mobileDataEnabled: Boolean
) : NetworkRestrictionCommandRunner {
    var failConnectionCheck: Boolean = false
    override var isConnected: Boolean = true
        get() {
            if (failConnectionCheck) throw IllegalStateException("test connection check failure")
            return field
        }
    var failWifiRestore: Boolean = false
    var failTokenCleanup: Boolean = false
    var unknownWifiState: Boolean = false
    var unknownMobileState: Boolean = false
    val commands = mutableListOf<String>()

    override suspend fun execute(command: String): String {
        commands += command
        if (command == "svc wifi enable" && failWifiRestore) throw IllegalStateException("test restore failure")
        if (command.startsWith("rm -f ") && failTokenCleanup) throw IllegalStateException("test cleanup failure")
        return when {
            command == "settings get global wifi_on" -> if (unknownWifiState) "null" else if (wifiEnabled) "1" else "0"
            command == "settings get global mobile_data" -> if (unknownMobileState) "null" else if (mobileDataEnabled) "1" else "0"
            command.startsWith("nohup sh -c") -> ""
            command.startsWith("echo ") -> ""
            command.startsWith("rm -f ") -> ""
            else -> {
                if (command.contains("svc wifi disable")) wifiEnabled = false
                if (command.contains("svc data disable")) mobileDataEnabled = false
                if (command.contains("svc wifi enable")) wifiEnabled = true
                if (command.contains("svc data enable")) mobileDataEnabled = true
                ""
            }
        }
    }
}
