package com.alipay.pi.testing

import com.alipay.pi.service.adb.AdbManager
import java.io.Closeable
import java.io.EOFException
import java.io.IOException

/** Explicitly owned, local-only input stream. No raw lines are logged or persisted. */
internal class RawTouchEventStream private constructor(
    private val input: Input,
    private val parser: RawTouchParser,
    private val onGesture: (RawTouchParser.Gesture) -> Unit,
    private val onSkipped: () -> Unit,
    private val onFailure: () -> Unit,
    private val typeA: RawTouchTypeAAdapter? = null,
    private val multiCapture: RawMultiTouchCapture? = null,
    private val onMultiGesture: (RawMultiTouchCapture.Result.Complete) -> Unit = {}
) : Closeable {
    internal interface Input : Closeable {
        fun readLine(): String
    }

    enum class State { RUNNING, STOPPED, ENDED, FAILED }

    private val lock = Any()
    @Volatile var state: State = State.RUNNING
        private set

    private val thread = Thread({ readLoop() }, "raw-touch-events").apply {
        isDaemon = true
        start()
    }

    private fun readLoop() {
        try {
            while (state == State.RUNNING) {
                val line = input.readLine()
                if (line.length > MAX_LINE_LENGTH) error("Event line too long")
                for (event in typeA?.accept(line) ?: listOf(line)) {
                    val multi = multiCapture?.accept(event).orEmpty()
                    if (multi.any { it == RawMultiTouchCapture.Result.Failure }) throw IOException("Multi-touch stream lost synchronization")
                    val rejected = parser.rejectedGestures
                    val gesture = parser.accept(event)
                    if (parser.lostSynchronization) throw IOException("Touch stream lost synchronization")
                    synchronized(lock) {
                        if (state == State.RUNNING) {
                            if (parser.rejectedGestures != rejected && multi.none { it is RawMultiTouchCapture.Result.Complete }) onSkipped()
                            if (gesture != null) onGesture(gesture)
                            multi.filterIsInstance<RawMultiTouchCapture.Result.Complete>().forEach(onMultiGesture)
                        }
                    }
                }
            }
        } catch (_: EOFException) {
            synchronized(lock) { if (state == State.RUNNING) state = State.ENDED }
        } catch (_: Exception) {
            synchronized(lock) { if (state == State.RUNNING) state = State.FAILED }
        } finally {
            runCatching { input.close() }
            if (state == State.FAILED || state == State.ENDED) onFailure()
        }
    }

    override fun close() {
        synchronized(lock) { if (state == State.RUNNING) state = State.STOPPED }
        runCatching { input.close() }
    }

    companion object {
        private const val MAX_LINE_LENGTH = 512

        suspend fun open(
            adb: AdbManager,
            device: RawTouchDeviceDiscovery.Device,
            naturalWidth: Int,
            naturalHeight: Int,
            rotation: Int,
            coordinateMapper: RawTouchCoordinateMapper,
            onGesture: (RawTouchParser.Gesture) -> Unit,
            onSkipped: () -> Unit = {},
            onFailure: () -> Unit = {},
            onMultiGesture: ((RawMultiTouchCapture.Result.Complete) -> Unit)? = null
        ): RawTouchEventStream {
            val parser = RawTouchParser(device.path, device.xAxis, device.yAxis, naturalWidth, naturalHeight, rotation, coordinateMapper)
            val stream = adb.openLocalHelperStream("getevent -lt ${device.path}")
            return try {
                RawTouchEventStream(object : Input {
                    override fun readLine(): String = try {
                        stream.source.readUtf8LineStrict(MAX_LINE_LENGTH.toLong())
                    } catch (_: EOFException) {
                        throw IOException("Touch stream ended or exceeded its line limit")
                    }
                    override fun close() = stream.close()
                }, parser, onGesture, onSkipped, onFailure,
                    if (device.protocol == RawTouchDeviceDiscovery.Protocol.TYPE_A) RawTouchTypeAAdapter(device) else null,
                    if (device.protocol == RawTouchDeviceDiscovery.Protocol.TYPE_B && onMultiGesture != null)
                        RawMultiTouchCapture(device, naturalWidth, naturalHeight, rotation, coordinateMapper.width, coordinateMapper.height, coordinateMapper) else null,
                    onMultiGesture ?: {})
            } catch (error: Exception) {
                stream.close()
                throw error
            }
        }

        internal fun startForTest(input: Input, parser: RawTouchParser, onFailure: () -> Unit = {}, onGesture: (RawTouchParser.Gesture) -> Unit) =
            RawTouchEventStream(input, parser, onGesture, {}, onFailure)

        internal fun startMultiForTest(input: Input, parser: RawTouchParser, capture: RawMultiTouchCapture,
                                       onSkipped: () -> Unit, onMulti: (RawMultiTouchCapture.Result.Complete) -> Unit) =
            RawTouchEventStream(input, parser, {}, onSkipped, {}, multiCapture = capture, onMultiGesture = onMulti)
    }
}
