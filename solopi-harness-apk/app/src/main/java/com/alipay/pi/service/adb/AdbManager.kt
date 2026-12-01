package com.alipay.pi.service.adb

import android.content.Context
import android.util.Log
import com.alipay.pi.data.model.AdbEndpoint
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.stream.AdbStream
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import com.flyfishxu.kadb.cert.KadbPrivateKeyStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.security.Security
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages ADB connections using the kadb library (pure Kotlin ADB protocol implementation).
 *
 * Supports:
 * - WiFi ADB connections (TCP) to local or remote devices
 * - Shell command execution via ADB protocol
 * - File push/pull via ADB protocol
 * - APK installation via ADB protocol
 * - Wireless debugging pairing (Android 11+)
 * - Connection state monitoring via [connectionState] StateFlow
 * - Automatic connection loss detection
 *
 * Requires BouncyCastle provider for RSA key generation (kadb dependency).
 */
@Singleton
class AdbManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val discovery: AdbDeviceDiscovery = AdbDeviceDiscovery(context)
) {
    companion object {
        private const val TAG = "AdbManager"
        const val DEFAULT_HOST = "localhost"
        const val DEFAULT_PORT = 5555
        private const val SHELL_TIMEOUT_MS = 30_000L
    }

    private val _connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected)
    val connectionState = _connectionState.asStateFlow()

    private var connectedHost: String = DEFAULT_HOST
    private var connectedPort: Int = DEFAULT_PORT
    private var connectedWirelessly = false

    @Volatile
    private var kadb: Kadb? = null

    private val mutex = Mutex()
    private var connectionGeneration = 0L
    private val reconnectPreference = AdbReconnectPreference()

    init {
        // Android ships a crippled "BC" provider that doesn't produce RSAPrivateCrtKey,
        // causing Kadb's CertUtils.derivePublicKey to fail with
        // "Only RSA private keys with CRT parameters are supported".
        // We must remove the system BC and insert the full BouncyCastle at position 1
        // so KeyFactory.getInstance("RSA") / KeyPairGenerator.getInstance("RSA")
        // uses BC's implementation instead of Conscrypt's OpenSSLRSAKey.
        val existingBc = Security.getProvider("BC")
        if (existingBc != null) {
            val removed = Security.removeProvider("BC")
            Log.i(TAG, "Removed system BC provider (class=${existingBc.javaClass.name}), success=$removed")
        }
        val bcProvider = org.bouncycastle.jce.provider.BouncyCastleProvider()
        val position = Security.insertProviderAt(bcProvider, 1)
        Log.i(TAG, "BouncyCastle provider inserted at position $position")

        // Persist ADB RSA key to file so it survives app restarts.
        // Without this, Kadb defaults to InMemoryPrivateKeyStore and generates
        // a new key on every process restart, causing the target device to
        // re-prompt for USB debugging authorization each time.
        val keyFile = context.filesDir.resolve("adbkey")
        val store = FilePrivateKeyStore(keyFile)
        KadbCert.configure(store, KadbCertPolicy(keySizeBits = 2048, certValidityDays = 3650, autoHealInvalidPrivateKey = true))
        Log.i(TAG, "KadbCert configured with file-based key store: ${keyFile.absolutePath}")
    }

    /**
     * Connect to an ADB device over TCP.
     * @param host Device hostname/IP (default: localhost for self-connect)
     * @param port ADB port (default: 5555)
     */
    suspend fun connect(host: String = DEFAULT_HOST, port: Int = DEFAULT_PORT) {
        connectInternal(host, port, replaceExisting = true)
    }

    /** Reuse any existing connection; never disconnect another caller's transport. */
    suspend fun connectIfDisconnected(host: String, port: Int) {
        connectInternal(host, port, replaceExisting = false)
    }

    internal suspend fun connectLocalWireless(port: Int? = null): Boolean {
        if (!DeviceDebugSettings.supportsWireless || (port != null && port !in 1..65535)) return false
        val wirelessPort = port ?: discovery.connectionPort() ?: return false
        connectInternal(DEFAULT_HOST, wirelessPort, replaceExisting = true, wireless = true)
        return isLocalWirelessConnected
    }

    internal suspend fun configureAutoEndpoint(endpoint: AdbEndpoint) = mutex.withLock {
        reconnectPreference.configure(endpoint)
    }

    internal suspend fun connectAutoIfDisconnected(localOnly: Boolean = false) {
        val (revision, initialGeneration) = mutex.withLock {
            if (isConnected || _connectionState.value is AdbConnectionState.Connecting) return
            reconnectPreference.revision to connectionGeneration
        }
        val wireless = discovery.connectionPort()?.let { AdbEndpoint(DEFAULT_HOST, it) }
        val candidates = mutex.withLock { reconnectPreference.candidates(wireless) }
        var generation = initialGeneration
        for (endpoint in candidates) {
            if (localOnly && !endpoint.isLoopback) continue
            generation = connectInternal(
                endpoint.host, endpoint.port, replaceExisting = false,
                wireless = endpoint.isLoopback && endpoint.port == wireless?.port,
                requiredRevision = revision, requiredGeneration = generation,
            ) ?: return
        }
    }

    /** Returns the failed generation only when a subsequent automatic fallback may proceed. */
    private suspend fun connectInternal(
        host: String,
        port: Int,
        replaceExisting: Boolean,
        wireless: Boolean = false,
        requiredRevision: Long? = null,
        requiredGeneration: Long? = null,
    ): Long? {
        Log.i(TAG, "connect() called: host=$host, port=$port")
        val (generation, preferenceRevision) = mutex.withLock {
            // Code security: discovery and failed attempts cannot supersede a newer manual connection.
            if (requiredRevision != null && requiredRevision != reconnectPreference.revision) return null
            if (requiredGeneration != null && requiredGeneration != connectionGeneration) return null
            if (_connectionState.value is AdbConnectionState.Connected) {
                if (!replaceExisting || (connectedHost == host && connectedPort == port)) {
                    if (replaceExisting) reconnectPreference.recordManual(AdbEndpoint(host, port), reconnectPreference.revision)
                    if (wireless && connectedHost == host && connectedPort == port) connectedWirelessly = true
                    Log.i(TAG, "Already connected to requested endpoint, reusing connection")
                    return null
                }
                Log.i(TAG, "ADB endpoint changed; reconnecting from $connectedHost:$connectedPort to $host:$port")
                runCatching { kadb?.close() }
                kadb = null
            }
            if (_connectionState.value is AdbConnectionState.Connecting) {
                if (!replaceExisting) {
                    Log.i(TAG, "Already connecting, preserving the active attempt")
                    return null
                }
                // Code security: the generation invalidates an older connection before replacing it.
                Log.i(TAG, "Replacing an in-progress ADB connection")
            }
            _connectionState.value = AdbConnectionState.Connecting
            ++connectionGeneration to reconnectPreference.revision
        }

        var pendingDevice: Kadb? = null
        try {
            val device = withContext(Dispatchers.IO) {
                Log.d(TAG, "Step 1: Creating Kadb instance for $host:$port...")
                val kadbInstance = try {
                    Kadb.create(host, port).also { pendingDevice = it }
                } catch (e: Exception) {
                    Log.e(TAG, "Step 1 FAILED: Kadb.create() threw ${e.javaClass.simpleName}: ${e.message}", e)
                    throw e
                }
                Log.d(TAG, "Step 1 OK: Kadb.create() returned successfully")

                Log.d(TAG, "Step 2: Verifying connection with shell('echo ok')...")
                try {
                    val response = kadbInstance.shell("echo ok")
                    if (wireless) check(response.exitCode == 0 && response.allOutput.trim() == "ok") {
                        "Wireless debugging did not return a successful shell verification"
                    }
                    Log.d(TAG, "Step 2 OK: shell verification response: exitCode=${response.exitCode}, output='${response.allOutput.trim()}'")
                } catch (e: Exception) {
                    Log.e(TAG, "Step 2 FAILED: shell verification threw ${e.javaClass.simpleName}: ${e.message}", e)
                    try { kadbInstance.close() } catch (_: Exception) {}
                    throw e
                }
                kadbInstance
            }
            mutex.withLock {
                if (connectionGeneration == generation && _connectionState.value is AdbConnectionState.Connecting &&
                    requiredRevision != null && requiredRevision != reconnectPreference.revision) {
                    _connectionState.value = AdbConnectionState.Disconnected
                    return null
                }
                if (connectionGeneration == generation && _connectionState.value is AdbConnectionState.Connecting) {
                    kadb = device
                    pendingDevice = null
                    connectedHost = host
                    connectedPort = port
                    connectedWirelessly = wireless
                    if (replaceExisting) reconnectPreference.recordManual(AdbEndpoint(host, port), preferenceRevision)
                    _connectionState.value = AdbConnectionState.Connected
                    Log.i(TAG, "Connected to ADB at $host:$port")
                } else {
                    Log.w(TAG, "State changed during connect (now ${_connectionState.value}), closing new connection")
                    return null
                }
            }
        } catch (e: Exception) {
            val cancelled = e is CancellationException || !currentCoroutineContext().isActive
            withContext(NonCancellable) {
                mutex.withLock {
                    if (connectionGeneration == generation && _connectionState.value is AdbConnectionState.Connecting) {
                        _connectionState.value = if (cancelled) AdbConnectionState.Disconnected
                        else AdbConnectionState.Error(e.message ?: "Connection failed")
                    }
                }
            }
            if (cancelled) currentCoroutineContext().ensureActive()
            if (e is CancellationException) throw e
            Log.e(TAG, "Failed to connect to ADB at $host:$port: ${e.javaClass.simpleName}: ${e.message}", e)
            return generation
        } finally {
            pendingDevice?.let { device -> runCatching { device.close() } }
        }
        return null
    }

    /**
     * Disconnect from the current ADB device.
     */
    fun disconnect() {
        Log.i(TAG, "disconnect() called")
        if (!mutex.tryLock()) {
            Log.w(TAG, "Disconnect skipped while another ADB state transition holds the lock")
            return
        }
        try {
            connectionGeneration++
            reconnectPreference.clear()
            kadb?.let { device ->
                try { device.close() } catch (e: Exception) { Log.w(TAG, "Error closing ADB connection: ${e.javaClass.simpleName}: ${e.message}") }
            }
            kadb = null
            connectedHost = DEFAULT_HOST
            connectedPort = DEFAULT_PORT
            connectedWirelessly = false
            _connectionState.value = AdbConnectionState.Disconnected
            Log.i(TAG, "Disconnected")
        } finally {
            mutex.unlock()
        }
    }

    /** Force a fresh transport to the most recently configured endpoint. */
    suspend fun reconnectLastEndpoint(): Boolean {
        val endpoint = mutex.withLock {
            connectionGeneration++
            val host = connectedHost
            val port = connectedPort
            runCatching { kadb?.close() }
            kadb = null
            _connectionState.value = AdbConnectionState.Disconnected
            Triple(host, port, connectedWirelessly)
        }
        connectInternal(endpoint.first, endpoint.second, replaceExisting = true, wireless = endpoint.third)
        repeat(50) {
            if (_connectionState.value !is AdbConnectionState.Connecting) return isConnected
            delay(100L)
        }
        return isConnected
    }

    /**
     * Execute a shell command on the connected ADB device.
     * @param command Shell command string
     * @return [AdbResult] with output or error
     */
    suspend fun executeShell(command: String): AdbResult {
        val device = kadb ?: return AdbResult.Error("ADB not connected")
        return withContext(Dispatchers.IO) {
            try {
                val response = device.shell(command)
                val output = response.allOutput
                if (response.exitCode != 0) {
                    AdbResult.Error("Exit code ${response.exitCode}: $output")
                } else {
                    AdbResult.Success(output)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                handleConnectionError(e, device)
                AdbResult.Error(e.message ?: "Shell command failed")
            }
        }
    }

    /** Opens an interactive stream only on an explicitly local ADB endpoint. */
    suspend fun openLocalHelperStream(command: String): AdbStream = openOwnedResource({ it.close() }) {
        mutex.withLock {
            check(connectedHost == "localhost" || connectedHost == "127.0.0.1" || connectedHost == "::1") {
                "Secondary display requires an ADB connection to this device"
            }
            check(_connectionState.value is AdbConnectionState.Connected) { "ADB not connected" }
            (kadb ?: error("ADB not connected")).open("exec:$command")
        }
    }

    /** Keep a multi-step file operation on one transport; do not replace it between create and cleanup. */
    internal suspend fun <T> withStableConnection(localOnly: Boolean, work: suspend () -> T): T? = mutex.withLock {
        if (!isConnected || kadb == null || (localOnly && !isLocalConnected)) null
        else withContext(StableConnectionContext(this)) { work() }
    }

    private class StableConnectionContext(val manager: AdbManager) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<StableConnectionContext>
    }

    internal suspend fun localConnectionGeneration(): Long? = mutex.withLock {
        if (isConnected && kadb != null && isLocalConnected) connectionGeneration else null
    }

    internal data class LocalEndpoint(val address: AdbEndpoint, val generation: Long)

    /** Snapshot the already authorized loopback address without holding the lock during sampling. */
    internal suspend fun localSamplingEndpoint(): LocalEndpoint? = withTimeoutOrNull(750L) {
        mutex.withLock {
            if (!isLocalConnected || kadb == null) null
            else LocalEndpoint(AdbEndpoint(connectedHost, connectedPort), connectionGeneration)
        }
    }

    /** Only call inside withStableConnection(localOnly = true); the caller owns the stream. */
    internal suspend fun openHelperOnStableLocalConnection(command: String): AdbStream = openOwnedResource({ it.close() }) {
        check(mutex.isLocked && isLocalConnected)
        (kadb ?: error("ADB not connected")).open("exec:$command")
    }

    /**
     * Install an APK on the connected device.
     * @param apkPath Local path to the APK file
     */
    suspend fun installApk(apkPath: String): AdbResult {
        val device = kadb ?: return AdbResult.Error("ADB not connected")
        return withContext(Dispatchers.IO) {
            try {
                val apkFile = File(apkPath)
                device.install(apkFile)
                AdbResult.Success("APK installed: $apkPath")
            } catch (e: Exception) {
                handleConnectionError(e, device)
                AdbResult.Error(e.message ?: "APK install failed")
            }
        }
    }

    /**
     * Push a local file to the connected device.
     * @param localPath Local file path
     * @param remotePath Remote device path
     */
    suspend fun pushFile(localPath: String, remotePath: String): AdbResult {
        val device = kadb ?: return AdbResult.Error("ADB not connected")
        return withContext(Dispatchers.IO) {
            try {
                val localFile = File(localPath)
                device.push(localFile, remotePath)
                AdbResult.Success("Pushed: $localPath -> $remotePath")
            } catch (e: Exception) {
                handleConnectionError(e, device)
                AdbResult.Error(e.message ?: "Push failed")
            }
        }
    }

    /**
     * Pull a file from the connected device to local storage.
     * @param remotePath Remote device file path
     * @param localPath Local destination path
     */
    suspend fun pullFile(remotePath: String, localPath: String): AdbResult {
        val device = kadb ?: return AdbResult.Error("ADB not connected")
        return withContext(Dispatchers.IO) {
            try {
                val localFile = File(localPath)
                device.pull(localFile, remotePath)
                AdbResult.Success("Pulled: $remotePath -> $localPath")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                handleConnectionError(e, device)
                AdbResult.Error(e.message ?: "Pull failed")
            }
        }
    }

    /**
     * Pair with a device using wireless debugging (Android 11+).
     * @param address Device address in "host:port" format
     * @param pairingCode Pairing code displayed on the device
     */
    suspend fun pair(address: String, pairingCode: String): AdbResult {
        return withContext(Dispatchers.IO) {
            try {
                val endpoint = AdbEndpoint.parse(address)
                Kadb.pair(endpoint.host, endpoint.port, pairingCode)
                AdbResult.Success("Paired with $address")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Code security: protocol errors from pairing must not expose any part of the code.
                Log.w(TAG, "ADB pairing failed: ${e.javaClass.simpleName}")
                AdbResult.Error("Pair failed")
            }
        }
    }

    /** Whether the ADB connection is currently active. */
    val isConnected: Boolean
        get() = _connectionState.value is AdbConnectionState.Connected

    internal suspend fun connectedEndpoint(): AdbEndpoint? = mutex.withLock {
        if (isConnected) AdbEndpoint(connectedHost, connectedPort) else null
    }

    val isLocalConnected: Boolean
        get() = isConnected && AdbEndpoint(connectedHost, connectedPort).isLoopback

    internal val isLocalWirelessConnected: Boolean
        get() = isLocalConnected && connectedWirelessly

    private suspend fun handleConnectionError(e: Exception, failedDevice: Kadb) {
        val msg = e.message ?: ""
        Log.w(TAG, "handleConnectionError: ${e.javaClass.simpleName}: $msg")
        if (!isAdbTransportFailure(e)) return
        fun invalidateIfCurrent() {
            // Code security: a failed operation may belong to a superseded transport.
            if (kadb !== failedDevice) return
            kadb = null
            _connectionState.value = AdbConnectionState.Error("Connection lost: $msg")
            Log.w(TAG, "ADB connection lost: $msg")
        }
        if (currentCoroutineContext()[StableConnectionContext]?.manager === this) invalidateIfCurrent()
        else mutex.withLock { invalidateIfCurrent() }
    }
}

internal fun isAdbTransportFailure(error: Exception): Boolean {
    if (error is IOException) return true
    val message = error.message.orEmpty()
    return message.contains("closed", ignoreCase = true) ||
        message.contains("reset", ignoreCase = true) ||
        message.contains("broken pipe", ignoreCase = true) ||
        message.contains("connection refused", ignoreCase = true)
}

/**
 * File-based [KadbPrivateKeyStore] that persists the ADB RSA private key
 * to disk so the same key is reused across app restarts. Without this,
 * Kadb defaults to InMemoryPrivateKeyStore and generates a new key on
 * every process restart, causing the target device to re-prompt for
 * USB debugging authorization.
 */
private class FilePrivateKeyStore(private val keyFile: File) : KadbPrivateKeyStore {

    override fun readPrivateKeyPem(): ByteArray? {
        return if (keyFile.exists()) keyFile.readBytes() else null
    }

    override fun writePrivateKeyPemAtomic(privateKeyPem: ByteArray) {
        val tmp = File(keyFile.parent, keyFile.name + ".tmp")
        tmp.writeBytes(privateKeyPem)
        if (!tmp.renameTo(keyFile)) {
            keyFile.writeBytes(privateKeyPem)
            tmp.delete()
        }
    }

    override fun clear() {
        keyFile.delete()
    }
}
