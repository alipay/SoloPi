package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.data.model.AdbEndpoint
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.stream.AdbStream
import java.io.File

internal interface LiveMultiTouchPeer : java.io.Closeable {
    val display: LiveInputSession.Display
    fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>)
    fun ping()
    fun checkActivity(digest: String)
    fun stop(): Boolean
}

/** Explicit v2 connection. The peer must run the identical APK and acknowledge every command. */
internal class LiveMultiInputPeer private constructor(
    private val device: Kadb,
    private val stream: AdbStream,
    override val display: LiveInputSession.Display
) : LiveMultiTouchPeer {
    private var sequence = 1L
    @Volatile private var closed = false

    @Synchronized override fun send(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>) {
        check(!closed && sequence <= MAX_EVENTS)
        require(pointers.all { it.x in 0 until display.width && it.y in 0 until display.height })
        exchange(LiveMultiProtocol.format(sequence, action, index, pointers), "OK $sequence")
        sequence++
    }

    @Synchronized override fun ping() {
        check(!closed && sequence <= MAX_EVENTS)
        exchange("PING $sequence", "OK $sequence")
        sequence++
    }

    @Synchronized override fun checkActivity(digest: String) {
        check(!closed && sequence <= MAX_EVENTS)
        require(digest.matches(Regex("^[0-9a-f]{64}$")))
        exchange("CHECK $sequence $digest", "OK $sequence")
        sequence++
    }

    @Synchronized override fun stop(): Boolean {
        if (closed || sequence > MAX_EVENTS) return false
        return try { exchange("STOP $sequence", "STOPPED $sequence"); true } catch (_: Exception) { false } finally { close() }
    }

    private fun exchange(request: String, expected: String) {
        try {
            stream.sink.writeUtf8(request).writeByte('\n'.code).flush()
            check(stream.source.readUtf8LineStrict(256) == expected) { "Peer rejected multi-touch input" }
        } catch (error: Exception) { close(); throw error }
    }

    override fun close() {
        closed = true
        runCatching { stream.close() }
        runCatching { device.close() }
    }

    companion object {
        private const val MAX_EVENTS = 100_000L

        fun connect(context: Context, endpoint: AdbEndpoint, target: String): LiveMultiInputPeer {
            require(context.packageName == "com.alipay.pi") { "Unexpected controller package" }
            require(target.length <= 255 && Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(target)) { "Invalid target package" }
            val expectedHash = LiveInputPeer.sha256(File(context.applicationInfo.sourceDir))
            val device = Kadb.create(endpoint.host, endpoint.port, 5_000, 5_000)
            var stream: AdbStream? = null
            try {
                val remoteApk = LiveInputPeer.readOneLine(device, "pm path com.alipay.pi").removePrefix("package:")
                require(LiveInputPeer.apkPath.matches(remoteApk) && ".." !in remoteApk) { "Peer APK path unavailable" }
                val actualHash = LiveInputPeer.readOneLine(device, "sha256sum '$remoteApk'").substringBefore(' ').lowercase()
                require(LiveInputPeer.digest.matches(actualHash) && actualHash == expectedHash) { "Peer controller APK differs" }
                stream = device.open("shell:CLASSPATH='$remoteApk' app_process /system/bin com.alipay.pi.testing.LiveInputHelperMain '$target' multi")
                val display = LiveMultiProtocol.parseReady(stream.source.readUtf8LineStrict(256))
                    ?: error("Peer does not support multi-touch protocol")
                return LiveMultiInputPeer(device, stream, display)
            } catch (error: Exception) {
                runCatching { stream?.close() }
                runCatching { device.close() }
                throw error
            }
        }
    }
}
