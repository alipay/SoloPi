package com.alipay.pi.testing

import com.alipay.pi.service.adb.AdbManager
import java.io.Closeable

/** Protocol-B frames only. The preparation gesture is consumed locally and never forwarded. */
internal class LiveMultiTouchEventStream private constructor(
    private val input: Input,
    private val parser: LiveMultiTouchFrameParser,
    private val preparation: LiveTouchParser,
    private val tracker: LiveMultiPointerTracker,
    private val onPrepared: () -> Boolean,
    private val onFrame: (LiveMultiTouchFrameParser.Frame, List<LiveMultiPointerTracker.Event>) -> Boolean,
    private val onFailure: () -> Unit
) : Closeable {
    internal interface Input : Closeable { fun readLine(): String }
    private val lock = Any()
    @Volatile private var running = true
    @Volatile var failureKind: String? = null
        private set
    private var preparing = true

    init {
        Thread({
            try {
                while (running) {
                    val line = input.readLine()
                    val preparationEvent = if (preparing) preparation.accept(line) else null
                    if (preparationEvent == LiveTouchParser.Event.Failure) error("Preparation input rejected")
                    val result = parser.accept(line)
                    if (result == LiveMultiTouchFrameParser.Result.Failure) error("Multi-touch input rejected")
                    if (result is LiveMultiTouchFrameParser.Result.Complete) {
                        synchronized(lock) {
                            if (!running) return@synchronized
                            if (preparing) {
                                if (preparationEvent == LiveTouchParser.Event.Prepared) {
                                    check(result.frame.contacts.isEmpty())
                                    parser.finishPreparation()
                                    preparing = false
                                    check(onPrepared())
                                }
                            } else {
                                val events = tracker.accept(result.frame.contacts, result.frame.timeMs, result.frame.released)
                                    ?: error("Invalid pointer transition")
                                if (events.isNotEmpty()) check(onFrame(result.frame, events)) { "Downstream rejected" }
                            }
                        }
                    } else if (preparationEvent == LiveTouchParser.Event.Prepared) error("Incomplete preparation frame")
                }
            } catch (error: Exception) {
                val failed = synchronized(lock) {
                    if (!running) false else {
                        failureKind = when (error.message) {
                            "Preparation input rejected" -> "preparation_parser"
                            "Multi-touch input rejected" -> "frame_parser"
                            "Invalid pointer transition" -> "pointer_tracker"
                            "Incomplete preparation frame" -> "preparation_frame"
                            "Downstream rejected" -> "downstream_rejected"
                            else -> "stream_or_callback"
                        }
                        running = false
                        true
                    }
                }
                if (failed) onFailure()
            } finally { runCatching { input.close() } }
        }, "live-multi-touch-events").apply { isDaemon = true; start() }
    }

    override fun close() {
        synchronized(lock) { running = false }
        runCatching { input.close() }
    }

    companion object {
        suspend fun open(adb: AdbManager, device: RawTouchDeviceDiscovery.Device, naturalWidth: Int, naturalHeight: Int,
            rotation: Int, mapper: RawTouchCoordinateMapper, onPrepared: () -> Boolean,
            onFrame: (LiveMultiTouchFrameParser.Frame, List<LiveMultiPointerTracker.Event>) -> Boolean,
            onFailure: () -> Unit): LiveMultiTouchEventStream {
            require(device.protocol == RawTouchDeviceDiscovery.Protocol.TYPE_B)
            require(Regex("/dev/input/event[0-9]+").matches(device.path))
            val input = adb.openLocalHelperStream("getevent -lt ${device.path}")
            return try {
                create(object : Input {
                    override fun readLine() = input.source.readUtf8LineStrict(512)
                    override fun close() = input.close()
                }, device, naturalWidth, naturalHeight, rotation, mapper, onPrepared, onFrame, onFailure)
            } catch (error: Exception) { input.close(); throw error }
        }

        internal fun create(input: Input, device: RawTouchDeviceDiscovery.Device, naturalWidth: Int, naturalHeight: Int,
            rotation: Int, mapper: RawTouchCoordinateMapper?, onPrepared: () -> Boolean,
            onFrame: (LiveMultiTouchFrameParser.Frame, List<LiveMultiPointerTracker.Event>) -> Boolean,
            onFailure: () -> Unit): LiveMultiTouchEventStream {
            val width = if (rotation % 2 == 0) naturalWidth else naturalHeight
            val height = if (rotation % 2 == 0) naturalHeight else naturalWidth
            return LiveMultiTouchEventStream(input, LiveMultiTouchFrameParser(device, naturalWidth, naturalHeight, rotation, mapper, allowIncompletePreparation = true),
                LiveTouchParser(device, naturalWidth, naturalHeight, rotation, true, mapper), LiveMultiPointerTracker(width, height),
                onPrepared, onFrame, onFailure)
        }
    }
}
