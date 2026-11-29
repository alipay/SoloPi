package com.alipay.pi.testing

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Owns one surface encoder and muxer. The caller supplies a managed destination and producer. */
internal class ScreenVideoEncoder private constructor(
    private val codec: MediaCodec,
    private val muxer: MediaMuxer,
    val inputSurface: Surface,
    private val onFailure: () -> Unit
) {
    data class Outcome(val successful: Boolean, val firstPresentationTimeUs: Long?, val lastPresentationTimeUs: Long?, val frames: Int)

    private val stopping = AtomicBoolean(false)
    private val completed = CountDownLatch(1)
    private val firstFrame = CountDownLatch(1)
    private val firstPts = AtomicReference<Long?>(null)
    @Volatile private var outcome: Outcome? = null
    private val worker = Thread(::drain, "screen-video-encoder").apply { isDaemon = true; start() }

    /** Presentation timestamp uses the producer's clock, prior to MP4 timestamp normalization. */
    fun awaitFirstFrame(timeoutMs: Long): Long? {
        require(timeoutMs in 1..10_000)
        if (!firstFrame.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        return firstPts.get()
    }

    /** Stop the producer before calling this; only a fully drained muxer is successful. */
    fun finish(timeoutMs: Long = FINISH_WAIT_MS): Outcome {
        require(timeoutMs in 1..10_000)
        stopping.set(true)
        if (!completed.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            worker.interrupt()
            return Outcome(false, firstPts.get(), null, 0)
        }
        return outcome ?: Outcome(false, firstPts.get(), null, 0)
    }

    private fun drain() {
        var started = false
        var track = -1
        var count = 0
        var first: Long? = null
        var last: Long? = null
        var failed = false
        var eosSent = false
        var deadline = Long.MAX_VALUE
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted) error("Encoder interrupted")
                if (stopping.get() && !eosSent) {
                    codec.signalEndOfInputStream()
                    eosSent = true
                    deadline = SystemClock.elapsedRealtime() + EOS_TIMEOUT_MS
                }
                if (eosSent && SystemClock.elapsedRealtime() > deadline) error("Encoder drain timed out")
                val index = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    check(!started) { "Encoder output format changed twice" }
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    started = true
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            check(started && track >= 0) { "Encoder output format unavailable" }
                            val timestamp = info.presentationTimeUs
                            if (first == null) {
                                first = timestamp
                                firstPts.set(timestamp)
                                firstFrame.countDown()
                            }
                            check(last == null || timestamp > last!!) { "Encoder timestamps are not increasing" }
                            last = timestamp
                            val data = requireNotNull(codec.getOutputBuffer(index))
                            data.position(info.offset)
                            data.limit(info.offset + info.size)
                            info.presentationTimeUs = timestamp - first!!
                            muxer.writeSampleData(track, data, info)
                            count++
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    } finally { codec.releaseOutputBuffer(index, false) }
                }
            }
            check(started && count > 0) { "No encoded frames" }
        } catch (_: Throwable) {
            failed = true
        } finally {
            if (started) runCatching { muxer.stop() }.onFailure { failed = true }
            runCatching { muxer.release() }.onFailure { failed = true }
            runCatching { codec.stop() }.onFailure { failed = true }
            runCatching { codec.release() }.onFailure { failed = true }
            runCatching { inputSurface.release() }.onFailure { failed = true }
            outcome = Outcome(!failed, first, last, count)
            firstFrame.countDown()
            completed.countDown()
            if (failed) runCatching(onFailure)
        }
    }

    companion object {
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val EOS_TIMEOUT_MS = 3_000L
        private const val FINISH_WAIT_MS = 5_000L

        fun availableEncoderNames(): List<String> = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { codec ->
                codec.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in codec.supportedTypes && runCatching {
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in
                        codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats
                }.getOrDefault(false)
            }.map { it.name }.distinct()

        fun open(file: File, width: Int, height: Int, frameRate: Int, bitrate: Int,
            limitInputRate: Boolean = true, encoderName: String? = null, onFailure: () -> Unit): ScreenVideoEncoder {
            require(width in 128..4096 && height in 128..4096 && width % 2 == 0 && height % 2 == 0)
            require(frameRate in 1..120 && bitrate in 100_000..50_000_000)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // Some Android implementations stop after ten repeats; this is not a
                // complete solution for long static screens and must not be used alone.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000L)
                // API 26 exposes no public constant; the optional key is tested there by value.
                if (limitInputRate) setFloat("max-fps-to-encoder", frameRate.toFloat())
            }
            val codec = if (encoderName == null) MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            else {
                require(encoderName in availableEncoderNames()) { "H.264 encoder unavailable" }
                MediaCodec.createByCodecName(encoderName)
            }
            var surface: Surface? = null
            var muxer: MediaMuxer? = null
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = codec.createInputSurface()
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                codec.start()
                return ScreenVideoEncoder(codec, muxer, surface, onFailure)
            } catch (error: Throwable) {
                runCatching { surface?.release() }
                runCatching { codec.stop() }
                runCatching { codec.release() }
                runCatching { muxer?.release() }
                throw error
            }
        }
    }
}
