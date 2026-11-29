package com.alipay.pi.testing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class HarnessAdbConnectCoordinatorTest {
    private class Connector(initiallyConnected: Boolean = false) : HarnessAdbConnector {
        @Volatile override var connected = initiallyConnected
        @Volatile override var local = initiallyConnected
        val attempts = AtomicInteger()
        val result = CompletableDeferred<Boolean>()
        override suspend fun connectConfigured(): Boolean {
            attempts.incrementAndGet()
            val value = result.await()
            connected = value
            local = value
            return value
        }
    }

    private suspend fun until(predicate: () -> Boolean) = withTimeout(2_000) {
        while (!predicate()) delay(5)
    }

    @Test fun existingConnectionIsReusedWithoutStartingAnotherAttempt() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val connector = Connector(true)
            val coordinator = HarnessAdbConnectCoordinator(connector, scope, 1000)
            val receipt = coordinator.start("one")
            assertEquals("connected", receipt.state)
            assertTrue(receipt.local)
            assertEquals(receipt, coordinator.start("one"))
            assertEquals(0, connector.attempts.get())
        } finally { scope.cancel() }
    }

    @Test fun activeRequestsAreDeduplicatedAndCannotBeEvicted() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val connector = Connector()
            val coordinator = HarnessAdbConnectCoordinator(connector, scope, 1000)
            assertEquals("connecting", coordinator.start("active").state)
            until { connector.attempts.get() == 1 }
            assertEquals("connecting", coordinator.start("active").state)
            repeat(20) { assertEquals("adb_connection_busy", coordinator.start("busy-$it").errorCode) }
            assertNotNull(coordinator.status("active"))
            assertNull(coordinator.status("busy-0"))
            connector.result.complete(true)
            until { coordinator.status("active")?.state == "connected" }
            assertTrue(coordinator.status("active")!!.local)
            assertEquals(1, connector.attempts.get())
        } finally { scope.cancel() }
    }

    @Test fun timeoutRemainsTerminalWhileLateConnectionFinishes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val connector = Connector()
            val coordinator = HarnessAdbConnectCoordinator(connector, scope, 40)
            coordinator.start("slow")
            until { coordinator.status("slow")?.errorCode == "adb_connection_timeout" }
            assertTrue(coordinator.status("slow")!!.cleanupPending)
            assertEquals("adb_connection_busy", coordinator.start("other").errorCode)
            connector.result.complete(true)
            until { coordinator.status("slow")?.cleanupPending == false }
            assertEquals("failed", coordinator.status("slow")!!.state)
            assertTrue(coordinator.status("slow")!!.connectionMayFinishLater)
            assertFalse(coordinator.status("slow")!!.connected)
            assertEquals("connected", coordinator.start("fresh").state)
        } finally { scope.cancel() }
    }

    @Test fun unsuccessfulConnectionProducesActionableFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val connector = Connector()
            val coordinator = HarnessAdbConnectCoordinator(connector, scope, 1000)
            coordinator.start("fails")
            connector.result.complete(false)
            until { coordinator.status("fails")?.state == "failed" }
            assertEquals("adb_connection_failed", coordinator.status("fails")!!.errorCode)
            assertTrue(coordinator.status("fails")!!.userActionRequired)
        } finally { scope.cancel() }
    }
}
