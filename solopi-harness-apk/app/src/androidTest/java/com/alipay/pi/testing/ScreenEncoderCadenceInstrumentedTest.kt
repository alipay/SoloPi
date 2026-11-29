package com.alipay.pi.testing

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.media.MediaMetadataRetriever
import android.graphics.Color
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES20
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic frames only: opt in on a disposable device, never captures its screen. */
@RunWith(AndroidJUnit4::class)
class ScreenEncoderCadenceInstrumentedTest {
    @Test fun relayDisplaysNewFramesAndStopsItsThread() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEncoder") == "1")
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "candidate-relay-change-${UUID.randomUUID()}.mp4")
        val failures = AtomicInteger()
        val encoder = ScreenVideoEncoder.open(output, 320, 240, 24, 500_000, limitInputRate = false) { failures.incrementAndGet() }
        val relay = ScreenFrameRelay.open(encoder.inputSurface, 320, 240, 24) { failures.incrementAndGet() }
        var source: EglRenderer? = null
        try {
            source = EglRenderer(relay.inputSurface)
            source.draw(0)
            assertTrue(encoder.awaitFirstFrame(5_000) != null)
            SystemClock.sleep(1_000)
            source.draw(1)
            SystemClock.sleep(1_000)
            source.close()
            source = null
            assertTrue(relay.stop())
            assertTrue(relay.stop())
            assertTrue(Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "screen-frame-relay" })
            assertTrue(encoder.finish().successful)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(output.absolutePath)
                val before = requireNotNull(retriever.getFrameAtTime(400_000, MediaMetadataRetriever.OPTION_CLOSEST))
                val after = requireNotNull(retriever.getFrameAtTime(1_500_000, MediaMetadataRetriever.OPTION_CLOSEST))
                try {
                    val beforeRed = Color.red(before.getPixel(160, 120))
                    val afterRed = Color.red(after.getPixel(160, 120))
                    assertTrue("Updated synthetic frame was not visible: $beforeRed -> $afterRed", afterRed > beforeRed + 100)
                } finally { before.recycle(); after.recycle() }
            } finally { retriever.release() }
            assertTrue(failures.get() == 0)
        } finally {
            source?.close()
            relay.stop()
            encoder.finish()
            output.delete()
        }
    }

    @Test fun relayKeepsLongStaticFrameAndPreservesOrientation() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEncoder") == "1")
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "candidate-relay-${UUID.randomUUID()}.mp4")
        val failures = AtomicInteger()
        val encoder = ScreenVideoEncoder.open(output, 320, 240, 24, 500_000, limitInputRate = false) { failures.incrementAndGet() }
        val relay = ScreenFrameRelay.open(encoder.inputSurface, 320, 240, 24) { failures.incrementAndGet() }
        var source: EglRenderer? = null
        try {
            source = EglRenderer(relay.inputSurface)
            source.drawPattern()
            assertTrue("Relay did not provide a first frame", encoder.awaitFirstFrame(5_000) != null)
            SystemClock.sleep(6_000)
            source.close()
            source = null
            assertTrue("Relay failed to stop", relay.stop())
            val result = encoder.finish()
            assertTrue("Relay encoding failed: $result", result.successful)
            assertTrue("Static frame was not repeated at the requested rate: $result", result.frames in 100..155)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(output.absolutePath)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                assertTrue("Static video is too short: $duration", duration in 5_400..7_000)
                val bitmap = requireNotNull(retriever.getFrameAtTime(1_000_000))
                try {
                    val tl = bitmap.getPixel(30, 30); val tr = bitmap.getPixel(290, 30)
                    val bl = bitmap.getPixel(30, 210); val br = bitmap.getPixel(290, 210)
                    assertTrue("Top left must be blue", Color.blue(tl) > 150 && Color.red(tl) < 100)
                    assertTrue("Top right must be yellow", Color.red(tr) > 150 && Color.green(tr) > 150 && Color.blue(tr) < 100)
                    assertTrue("Bottom left must be red", Color.red(bl) > 150 && Color.green(bl) < 100)
                    assertTrue("Bottom right must be green", Color.green(br) > 150 && Color.red(br) < 100)
                } finally { bitmap.recycle() }
                Log.i(TAG, "candidate_relay=$result durationMs=$duration")
            } finally { retriever.release() }
            assertTrue(failures.get() == 0)
        } finally {
            source?.close()
            relay.stop()
            encoder.finish()
            output.delete()
        }
    }

    @Test fun candidateLimitsDynamicFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEncoder") == "1")
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "candidate-dynamic-${UUID.randomUUID()}.mp4")
        val encoder = ScreenVideoEncoder.open(output, 320, 240, 24, 500_000) { }
        var renderer: EglRenderer? = null
        try {
            renderer = EglRenderer(encoder.inputSurface)
            val began = SystemClock.elapsedRealtime()
            var frame = 0
            while (SystemClock.elapsedRealtime() - began < 2_000) {
                renderer.draw(frame++)
                SystemClock.sleep(10)
            }
            renderer.close()
            renderer = null
            val result = encoder.finish()
            assertTrue("Encoder failed: $result", result.successful)
            assertTrue("Unexpected frame count: $result", result.frames in 30..55)
            assertTrue("Unexpected timestamp span: $result", result.lastPresentationTimeUs!! - result.firstPresentationTimeUs!! in 1_500_000..2_200_000)
            Log.i(TAG, "candidate_dynamic=$result")
        } finally {
            renderer?.close()
            encoder.finish()
            output.delete()
        }
    }

    @Test fun candidateMuxesStaticFramesAndReleasesOnRepeatedFinish() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEncoder") == "1")
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "candidate-${UUID.randomUUID()}.mp4")
        val errors = AtomicInteger()
        val encoder = ScreenVideoEncoder.open(output, 320, 240, 24, 500_000) { errors.incrementAndGet() }
        var renderer: EglRenderer? = null
        try {
            renderer = EglRenderer(encoder.inputSurface)
            renderer.draw(0)
            val first = encoder.awaitFirstFrame(5_000)
            assertTrue("First encoded frame was not observed", first != null)
            SystemClock.sleep(3_000)
            renderer.close()
            renderer = null
            val result = encoder.finish()
            assertTrue("Encoder did not finish successfully: $result", result.successful)
            assertTrue("Static repeat did not produce enough frames: $result", result.frames >= 10)
            assertTrue(result.firstPresentationTimeUs == first && result.lastPresentationTimeUs!! > first!!)
            assertTrue(encoder.finish() == result)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(output.absolutePath)
                extractor.selectTrack(0)
                val durationMs = extractor.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) / 1_000
                assertTrue("Unexpected MP4 duration: $durationMs", durationMs in 2_500..3_500)
                assertTrue("First MP4 frame is not normalized", extractor.sampleTime in 0L..50_000L)
                Log.i(TAG, "candidate_static=$result durationMs=$durationMs firstSampleUs=${extractor.sampleTime}")
            } finally { extractor.release() }
            assertTrue(errors.get() == 0)
        } finally {
            renderer?.close()
            encoder.finish()
            output.delete()
        }
    }

    @Test fun candidateRejectsEmptyInputAndReleasesResources() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEncoder") == "1")
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "candidate-empty-${UUID.randomUUID()}.mp4")
        val failures = AtomicInteger()
        val encoder = ScreenVideoEncoder.open(output, 320, 240, 24, 500_000) { failures.incrementAndGet() }
        try {
            val result = encoder.finish()
            assertTrue("Empty recording must fail", !result.successful && result.frames == 0)
            assertTrue(encoder.finish() == result)
            repeat(100) { if (failures.get() == 0) SystemClock.sleep(10) }
            assertTrue("Encoder failure callback was not delivered once", failures.get() == 1)
        } finally { output.delete() }
    }

    @Test fun compareOptionalSurfaceEncoderControls() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableEncoder") == "1")
        val staticBase = sample(dynamic = false, repeat = false, maxFps = false)
        val staticRepeat = sample(dynamic = false, repeat = true, maxFps = false, verifyMux = true)
        val dynamicBase = sample(dynamic = true, repeat = false, maxFps = false)
        val dynamicLimited = sample(dynamic = true, repeat = false, maxFps = true)
        assertTrue(staticBase.count > 0 && staticRepeat.count > 0 && dynamicBase.count > 0)
        assertTrue("Synthetic repeated frames did not preserve MP4 duration", (staticRepeat.muxedDurationMs ?: 0L) in 2_000..3_500)
        Log.i(TAG, "static_base=$staticBase static_repeat=$staticRepeat dynamic_base=$dynamicBase dynamic_limited=$dynamicLimited")
    }

    private data class Result(val count: Int, val spanMs: Long, val elapsedMs: Long, val muxedDurationMs: Long? = null)

    private fun sample(dynamic: Boolean, repeat: Boolean, maxFps: Boolean, verifyMux: Boolean = false): Result {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val output = if (verifyMux) File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "cadence-${UUID.randomUUID()}.mp4") else null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var track = -1
        var surface: Surface? = null
        var egl: EglRenderer? = null
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 320, 240).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 24)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (repeat) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 250_000L)
                // Probe the optional key on API 26 too, where the constant is not public.
                if (maxFps) setFloat("max-fps-to-encoder", 24f)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            if (output != null) muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec.start()
            egl = EglRenderer(surface)
            val timestamps = mutableListOf<Long>()
            val info = MediaCodec.BufferInfo()
            fun drain(timeoutUs: Long): Boolean {
                val index = codec.dequeueOutputBuffer(info, timeoutUs)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && muxer != null) {
                    check(!muxerStarted)
                    track = muxer!!.addTrack(codec.outputFormat)
                    muxer!!.start()
                    muxerStarted = true
                }
                if (index >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        timestamps += info.presentationTimeUs
                        if (muxer != null) {
                            check(muxerStarted && track >= 0)
                            val encoded = requireNotNull(codec.getOutputBuffer(index))
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            muxer!!.writeSampleData(track, encoded, info)
                        }
                    }
                    val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                    return ended
                }
                return false
            }
            val began = SystemClock.elapsedRealtime()
            val duration = if (dynamic) 2_000L else 3_000L
            var nextFrame = began
            var frame = 0
            while (SystemClock.elapsedRealtime() - began < duration) {
                val now = SystemClock.elapsedRealtime()
                if ((dynamic && now >= nextFrame) || frame == 0) {
                    egl.draw(frame++)
                    nextFrame = now + 10
                }
                while (drain(0)) { }
                SystemClock.sleep(5)
            }
            codec.signalEndOfInputStream()
            val deadline = SystemClock.elapsedRealtime() + 3_000
            var ended = false
            while (!ended && SystemClock.elapsedRealtime() < deadline) ended = drain(10_000)
            assertTrue("Encoder did not signal end of stream", ended)
            val muxDuration = if (output != null) {
                check(muxerStarted)
                muxer!!.stop()
                muxerStarted = false
                muxer!!.release()
                muxer = null
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(output.absolutePath)
                    check(extractor.trackCount > 0)
                    extractor.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) / 1_000L
                } finally { extractor.release() }
            } else null
            return Result(timestamps.size, if (timestamps.size > 1) (timestamps.last() - timestamps.first()) / 1_000 else 0,
                SystemClock.elapsedRealtime() - began, muxDuration)
        } finally {
            egl?.close()
            surface?.release()
            runCatching { codec.stop() }
            codec.release()
            if (muxerStarted) runCatching { muxer?.stop() }
            muxer?.release()
            output?.delete()
        }
    }

    private class EglRenderer(surface: Surface) : AutoCloseable {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val context: android.opengl.EGLContext
        private val window: android.opengl.EGLSurface
        init {
            check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
            val attributes = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142, 1, EGL14.EGL_NONE)
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] == 1)
            val config = requireNotNull(configs[0])
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(context != EGL14.EGL_NO_CONTEXT && window != EGL14.EGL_NO_SURFACE)
            check(EGL14.eglMakeCurrent(display, window, window, context))
        }
        fun draw(frame: Int) {
            GLES20.glClearColor(if (frame % 2 == 0) 0.1f else 0.9f, 0.3f, 0.5f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            EGLExt.eglPresentationTimeANDROID(display, window, System.nanoTime())
            check(EGL14.eglSwapBuffers(display, window))
        }
        fun drawPattern() {
            GLES20.glViewport(0, 0, 320, 240)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            fun fill(x: Int, y: Int, r: Float, g: Float, b: Float) {
                GLES20.glScissor(x, y, 160, 120)
                GLES20.glClearColor(r, g, b, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            fill(0, 0, 1f, 0f, 0f); fill(160, 0, 0f, 1f, 0f)
            fill(0, 120, 0f, 0f, 1f); fill(160, 120, 1f, 1f, 0f)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            EGLExt.eglPresentationTimeANDROID(display, window, System.nanoTime())
            check(EGL14.eglSwapBuffers(display, window))
        }
        override fun close() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, window)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
    }
    private companion object { const val TAG = "SolopiEncoderCadence" }
}
