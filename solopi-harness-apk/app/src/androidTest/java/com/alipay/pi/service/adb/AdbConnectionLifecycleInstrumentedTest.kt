package com.alipay.pi.service.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.AdbEndpoint
import com.flyfishxu.kadb.Kadb
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses only two loopback sockets owned by each test. */
@RunWith(AndroidJUnit4::class)
class AdbConnectionLifecycleInstrumentedTest {
    @Test fun transportFailureInsideStableConnectionDoesNotDeadlock() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("disposableAdbBridgePort")?.toIntOrNull()
        assumeTrue(port != null && port in 1024..65535)
        val manager = AdbManager(ApplicationProvider.getApplicationContext<Context>())
        try {
            manager.configureAutoEndpoint(AdbEndpoint("127.0.0.1", requireNotNull(port)))
            manager.connect("127.0.0.1", port)
            val field = AdbManager::class.java.getDeclaredField("kadb").apply { isAccessible = true }
            val transport = field.get(manager) as Kadb
            val handler = AdbManager::class.java.getDeclaredMethod("handleConnectionError", Exception::class.java, Kadb::class.java, Continuation::class.java)
                .apply { isAccessible = true }
            withTimeout(2_000) {
                manager.withStableConnection(localOnly = true) {
                    suspendCoroutine<Unit> { continuation ->
                        val result = handler.invoke(manager, IOException("test locked transport loss"), transport, continuation)
                        if (result !== COROUTINE_SUSPENDED) continuation.resume(Unit)
                    }
                }
            }
            assertTrue(manager.connectionState.value is AdbConnectionState.Error)
            transport.close()
            withTimeout(15_000) { manager.connectAutoIfDisconnected() }
            assertTrue("Could not reconnect after locked failure", manager.isLocalConnected)
        } finally { manager.disconnect() }
    }

    @Test fun changedConfigurationSupersedesPendingAutomaticConnection() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("disposableAdbBridgePort")?.toIntOrNull()
        assumeTrue(port != null && port in 1024..65535)
        val manager = AdbManager(ApplicationProvider.getApplicationContext<Context>())
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 10_000 }
        try {
            manager.configureAutoEndpoint(AdbEndpoint("127.0.0.1", server.localPort))
            val stale = async(Dispatchers.IO) { manager.connectAutoIfDisconnected() }
            val socket = withContext(Dispatchers.IO) { server.accept() }
            manager.configureAutoEndpoint(AdbEndpoint("127.0.0.1", requireNotNull(port)))
            socket.close()
            withTimeout(10_000) { stale.await() }
            withTimeout(15_000) { manager.connectAutoIfDisconnected() }
            assertTrue(manager.isLocalConnected)
            assertTrue(manager.executeShell("echo new_configuration") is AdbResult.Success)
        } finally { manager.disconnect(); server.close() }
    }

    @Test fun reconnectsManualLocalEndpointAfterTransportLoss() = runBlocking {
        val port = InstrumentationRegistry.getArguments().getString("disposableAdbBridgePort")?.toIntOrNull()
        assumeTrue(port != null && port in 1024..65535)
        val manager = AdbManager(ApplicationProvider.getApplicationContext<Context>())
        val unavailable = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        try {
            manager.configureAutoEndpoint(AdbEndpoint("127.0.0.1", unavailable))
            manager.connect("127.0.0.1", requireNotNull(port))
            assertTrue(manager.isLocalConnected)
            val field = AdbManager::class.java.getDeclaredField("kadb").apply { isAccessible = true }
            val transport = field.get(manager) as Kadb
            val handler = AdbManager::class.java.getDeclaredMethod("handleConnectionError", Exception::class.java, Kadb::class.java, Continuation::class.java)
                .apply { isAccessible = true }
            suspendCoroutine<Unit> { continuation ->
                val result = handler.invoke(manager, IOException("test transport loss"), transport, continuation)
                if (result !== COROUTINE_SUSPENDED) continuation.resume(Unit)
            }
            transport.close()
            assertTrue("Expected transport failure", !manager.isConnected)
            withTimeout(15_000) { manager.connectAutoIfDisconnected() }
            assertTrue("Manual local endpoint was not retried", manager.isLocalConnected)
            assertTrue(manager.executeShell("echo reconnect_check") is AdbResult.Success)
        } finally { manager.disconnect() }
    }

    @Test fun oldShellFailureDoesNotDisconnectReplacement() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val firstPort = args.getString("disposableAdbBridgePort")?.toIntOrNull()
        val secondPort = args.getString("disposableAdbBridgePort2")?.toIntOrNull()
        assumeTrue(firstPort != null && secondPort != null && firstPort != secondPort)
        val manager = AdbManager(ApplicationProvider.getApplicationContext<Context>())
        try {
            manager.connect("127.0.0.1", requireNotNull(firstPort))
            assertTrue(manager.isLocalConnected)
            val oldCommand = async(Dispatchers.IO) { manager.executeShell("sleep 5") }
            delay(300)
            manager.connect("127.0.0.1", requireNotNull(secondPort))
            withTimeout(10_000) { oldCommand.await() }
            assertTrue("Old command disconnected the replacement", manager.isLocalConnected)
            assertTrue(manager.executeShell("echo replacement_ok") is AdbResult.Success)
        } finally { manager.disconnect() }
    }

    @Test fun manualConnectionReplacesPendingAutomaticAttempt() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("disposableAdbBridgePort")?.toIntOrNull()
        assumeTrue(port != null && port in 1024..65535)
        val manager = AdbManager(ApplicationProvider.getApplicationContext<Context>())
        val staleServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 10_000 }
        try {
            val stale = async(Dispatchers.IO) { manager.connectIfDisconnected("127.0.0.1", staleServer.localPort) }
            val staleSocket = withContext(Dispatchers.IO) { staleServer.accept() }
            try {
                withTimeout(15_000) { manager.connect("127.0.0.1", requireNotNull(port)) }
                assertTrue("Manual connection did not replace the pending attempt", manager.isLocalConnected)
                staleSocket.close()
                withTimeout(10_000) { stale.await() }
                assertTrue("Stale connection changed the new connection state", manager.isLocalConnected)
                val result = manager.executeShell("echo manual_connection_check")
                assertTrue(result is AdbResult.Success)
                assertEquals("manual_connection_check", (result as AdbResult.Success).output.trim())
            } finally { staleSocket.close() }
        } finally { manager.disconnect(); staleServer.close() }
    }

    @Test fun automaticConnectionDoesNotReplacePendingManualAttempt() = runBlocking {
        val manager = AdbManager(ApplicationProvider.getApplicationContext<Context>())
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 10_000 }
        try {
            val manual = async(Dispatchers.IO) { manager.connect("127.0.0.1", server.localPort) }
            val socket = withContext(Dispatchers.IO) { server.accept() }
            try {
                withTimeout(2_000) { manager.connectIfDisconnected("127.0.0.1", 1) }
                assertTrue(manager.connectionState.value is AdbConnectionState.Connecting)
            } finally { socket.close() }
            withTimeout(10_000) { manual.await() }
            assertTrue(manager.connectionState.value is AdbConnectionState.Error)
        } finally { manager.disconnect(); server.close() }
    }

    @Test fun connectIfDisconnectedPreservesAnExistingTransport(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("disposableAdbBridgePort")?.toIntOrNull()
        assumeTrue(port != null && port in 1024..65535)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = AdbManager(context)
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        try {
            withTimeout(15_000) { manager.connect("127.0.0.1", requireNotNull(port)) }
            assertTrue(manager.isLocalConnected)
            withTimeout(5_000) { manager.connectIfDisconnected("127.0.0.1", closedPort) }
            assertTrue(manager.isLocalConnected)
            val result = manager.executeShell("echo harness_reuse_check")
            assertTrue(result is AdbResult.Success)
            assertEquals("harness_reuse_check", (result as AdbResult.Success).output.trim())
        } finally { manager.disconnect() }
    }

    @Test fun lateOldFailureDoesNotChangeNewConnectingState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = AdbManager(context)
        val firstServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 10_000 }
        val secondServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 10_000 }
        try {
            val first = async(Dispatchers.IO) { manager.connect("127.0.0.1", firstServer.localPort) }
            val firstSocket = withContext(Dispatchers.IO) { firstServer.accept() }
            manager.disconnect()
            val second = async(Dispatchers.IO) { manager.connect("127.0.0.1", secondServer.localPort) }
            val secondSocket = withContext(Dispatchers.IO) { secondServer.accept() }
            try {
                firstSocket.close()
                withTimeout(10_000) { first.await() }
                assertTrue(manager.connectionState.value is AdbConnectionState.Connecting)
            } finally { secondSocket.close() }
            withTimeout(10_000) { second.await() }
            assertTrue(manager.connectionState.value is AdbConnectionState.Error)
        } finally { manager.disconnect(); firstServer.close(); secondServer.close() }
    }

    @Test fun cancellationDoesNotLeaveAnUnownedConnectingState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = AdbManager(context)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 10_000 }
        try {
            val job = async(Dispatchers.IO) { manager.connect("127.0.0.1", server.localPort) }
            val socket = withContext(Dispatchers.IO) { server.accept() }
            job.cancel()
            socket.close()
            withTimeout(10_000) { job.join() }
            assertTrue(manager.connectionState.value is AdbConnectionState.Disconnected)
        } finally { manager.disconnect(); server.close() }
    }
}
