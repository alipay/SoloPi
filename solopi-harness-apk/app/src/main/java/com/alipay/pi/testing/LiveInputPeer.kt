package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.data.model.AdbEndpoint
import com.alipay.pi.service.adb.AdbManager
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.stream.AdbStream
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject

/** The ADB manager initializes the persistent device identity before any peer connection. */
internal class LiveInputPeerFactory @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @Suppress("unused") private val adbManager: AdbManager
) {
    fun connect(endpoint: AdbEndpoint, target: String): LiveInputPeer = LiveInputPeer.connect(context, endpoint, target)
    fun connectMulti(endpoint: AdbEndpoint, target: String): LiveMultiInputPeer = LiveMultiInputPeer.connect(context, endpoint, target)
}

/** Blocking peer connection; callers must use an IO worker and close it on timeout/cancellation. */
internal class LiveInputPeer private constructor(
    private val device: Kadb,
    private val stream: AdbStream,
    override val display: LiveInputSession.Display
) : LiveTouchPeer {
    private var sequence = 1L
    @Volatile private var closed = false

    @Synchronized override fun send(action: LiveInputSession.Action, x: Int, y: Int) {
        check(!closed && sequence <= MAX_EVENTS) { "Peer is closed or event limit reached" }
        require(action != LiveInputSession.Action.CANCEL && x in 0 until display.width && y in 0 until display.height)
        exchange("${action.name} $sequence $x $y", "OK $sequence")
        sequence++
    }

    @Synchronized override fun ping() {
        check(!closed && sequence <= MAX_EVENTS) { "Peer is closed or event limit reached" }
        exchange("PING $sequence", "OK $sequence")
        sequence++
    }

    @Synchronized override fun checkActivity(digest: String) {
        check(!closed && sequence <= MAX_EVENTS) { "Peer is closed or event limit reached" }
        require(digest.matches(Regex("^[0-9a-f]{64}$")))
        exchange("CHECK $sequence $digest", "OK $sequence")
        sequence++
    }

    /** Only a STOP acknowledgement confirms that the remote helper accepted the release. */
    @Synchronized override fun stop(): Boolean {
        if (closed || sequence > MAX_EVENTS) return false
        return try { exchange("STOP $sequence", "STOPPED $sequence"); true } catch (_: Exception) { false } finally { close() }
    }

    private fun exchange(request: String, expected: String) {
        try {
            stream.sink.writeUtf8(request).writeByte('\n'.code).flush()
            check(stream.source.readUtf8LineStrict(MAX_REPLY_BYTES) == expected) { "Peer rejected input" }
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    override fun close() {
        closed = true
        runCatching { stream.close() }
        runCatching { device.close() }
    }

    companion object {
        private const val MAX_REPLY_BYTES = 256L
        private const val MAX_EVENTS = 100_000L
        internal val apkPath = Regex("^/data/app/[A-Za-z0-9_+~=.\\-/]+/base\\.apk$")
        internal val digest = Regex("^[0-9a-f]{64}$")

        /** Requires the identical controller APK installed on the peer and an authorized ADB connection. */
        fun connect(context: Context, endpoint: AdbEndpoint, target: String): LiveInputPeer {
            val expectedHash = sha256(File(context.applicationInfo.sourceDir))
            val device = Kadb.create(endpoint.host, endpoint.port, 5_000, 5_000)
            var stream: AdbStream? = null
            try {
                val packageName = context.packageName
                require(packageName == "com.alipay.pi") { "Unexpected controller package" }
                require(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(target) && target.length <= 255) { "Invalid target package" }
                val remoteApk = readOneLine(device, "pm path com.alipay.pi").removePrefix("package:")
                require(apkPath.matches(remoteApk) && ".." !in remoteApk) { "Peer APK path unavailable" }
                val actualHash = readOneLine(device, "sha256sum '$remoteApk'").substringBefore(' ').lowercase()
                require(digest.matches(actualHash) && actualHash == expectedHash) { "Peer controller APK differs" }
                stream = device.open("shell:CLASSPATH='$remoteApk' app_process /system/bin com.alipay.pi.testing.LiveInputHelperMain '$target'")
                val display = parseReady(stream.source.readUtf8LineStrict(MAX_REPLY_BYTES))
                    ?: error("Peer does not support live input")
                return LiveInputPeer(device, stream, display)
            } catch (error: Exception) {
                runCatching { stream?.close() }
                runCatching { device.close() }
                throw error
            }
        }

        internal fun parseReady(value: String): LiveInputSession.Display? {
            val parts = value.split(' ')
            if (parts.size != 5 || parts[0] != "READY" || parts[1] != "1") return null
            val width = parts[2].toIntOrNull()?.takeIf { it in 2..16_384 } ?: return null
            val height = parts[3].toIntOrNull()?.takeIf { it in 2..16_384 } ?: return null
            val rotation = parts[4].toIntOrNull()?.takeIf { it in 0..3 } ?: return null
            return LiveInputSession.Display(width, height, rotation)
        }

        internal fun readOneLine(device: Kadb, command: String): String {
            val stream = device.open("shell:$command")
            return try { stream.source.readUtf8LineStrict(MAX_REPLY_BYTES).trim() } finally { stream.close() }
        }

        internal fun sha256(file: File): String {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            return hash.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
