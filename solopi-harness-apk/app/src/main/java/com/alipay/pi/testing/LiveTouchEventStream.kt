package com.alipay.pi.testing

import com.alipay.pi.service.adb.AdbManager
import java.io.Closeable

/** Local ADB only. Callbacks must not block; a rejected frame terminates the stream. */
internal class LiveTouchEventStream private constructor(
    private val input: Input,
    private val parser: LiveTouchParser,
    private val onEvent: (LiveTouchParser.Event) -> Boolean,
    private val onFailure: () -> Unit,
    private val typeA: RawTouchTypeAAdapter? = null
) : Closeable {
    internal interface Input : Closeable { fun readLine(): String }
    private val lock = Any()
    @Volatile private var running = true

    init {
        Thread({
            try {
                while (running) {
                    val line = input.readLine()
                    for (translated in typeA?.accept(line) ?: listOf(line)) {
                        val event = parser.accept(translated) ?: continue
                        synchronized(lock) {
                            if (running && (event == LiveTouchParser.Event.Failure || !onEvent(event))) error("Live input rejected")
                        }
                    }
                }
            } catch (_: Exception) {
                val failed = synchronized(lock) {
                    if (!running) false else { running = false; true }
                }
                if (failed) onFailure()
            } finally { runCatching { input.close() } }
        }, "live-touch-events").apply { isDaemon = true; start() }
    }

    override fun close() {
        synchronized(lock) { running = false }
        runCatching { input.close() }
    }

    companion object {
        suspend fun open(
            adb: AdbManager,
            device: RawTouchDeviceDiscovery.Device,
            naturalWidth: Int,
            naturalHeight: Int,
            rotation: Int,
            coordinateMapper: RawTouchCoordinateMapper,
            onEvent: (LiveTouchParser.Event) -> Boolean,
            onFailure: () -> Unit,
            requirePreparation: Boolean = false
        ): LiveTouchEventStream {
            val parser = LiveTouchParser(device, naturalWidth, naturalHeight, rotation, requirePreparation, coordinateMapper)
            val stream = adb.openLocalHelperStream("getevent -lt ${device.path}")
            return try {
                LiveTouchEventStream(object : Input {
                    override fun readLine() = stream.source.readUtf8LineStrict(512)
                    override fun close() = stream.close()
                }, parser, onEvent, onFailure,
                    if (device.protocol == RawTouchDeviceDiscovery.Protocol.TYPE_A) RawTouchTypeAAdapter(device) else null)
            } catch (error: Exception) { stream.close(); throw error }
        }

        internal fun startForTest(input: Input, parser: LiveTouchParser, onEvent: (LiveTouchParser.Event) -> Boolean, onFailure: () -> Unit) =
            LiveTouchEventStream(input, parser, onEvent, onFailure)
    }
}
