package com.alipay.pi.testing

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Experimental in-memory surface relay. It does not read or save frames. */
internal class ScreenFrameRelay private constructor(
    private val output: Surface,
    private val width: Int,
    private val height: Int,
    private val frameRate: Int,
    private val onFailure: () -> Unit
) {
    private val thread = HandlerThread("screen-frame-relay").apply { start() }
    private val handler = Handler(thread.looper)
    private val ready = CountDownLatch(1)
    private val done = CountDownLatch(1)
    private val stopping = AtomicBoolean(false)
    @Volatile private var state: GlState? = null
    @Volatile private var failed = false
    private var nextFrameNs = 0L

    val inputSurface: Surface get() = requireNotNull(state).inputSurface

    private val tick = object : Runnable {
        override fun run() {
            if (stopping.get()) { dispose(); return }
            try {
                val now = System.nanoTime()
                state?.draw(now)
                val interval = 1_000_000_000L / frameRate
                nextFrameNs = if (nextFrameNs == 0L || nextFrameNs + interval <= now) now + interval else nextFrameNs + interval
                handler.postDelayed(this, ((nextFrameNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L))
            } catch (_: Throwable) {
                failed = true
                stopping.set(true)
                dispose()
                runCatching(onFailure)
            }
        }
    }

    init {
        handler.post {
            try {
                if (!stopping.get()) state = GlState(output, width, height, handler)
            } catch (_: Throwable) {
                failed = true
                stopping.set(true)
            } finally { ready.countDown() }
            if (stopping.get()) {
                dispose()
                if (failed) runCatching(onFailure)
            } else handler.post(tick)
        }
    }

    private fun dispose() {
        handler.removeCallbacks(tick)
        runCatching { state?.close() }.onFailure { failed = true }
        state = null
        done.countDown()
        thread.quitSafely()
    }

    /** Stops the producer and releases EGL on its owning thread. */
    fun stop(timeoutMs: Long = 5_000): Boolean {
        require(timeoutMs in 1..10_000)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        if (stopping.compareAndSet(false, true)) handler.post { dispose() }
        if (Thread.currentThread() === thread) return false
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) { thread.interrupt(); return false }
        val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        thread.join(remaining)
        return !failed && !thread.isAlive
    }

    private class GlState(output: Surface, width: Int, height: Int, handler: Handler) : AutoCloseable {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private var context = EGL14.EGL_NO_CONTEXT
        private var window = EGL14.EGL_NO_SURFACE
        private var texture = 0
        private var program = 0
        private var textureSource: SurfaceTexture? = null
        lateinit var inputSurface: Surface
            private set
        private var available = false
        private var hasFrame = false
        private val matrix = FloatArray(16)
        private val coordinates = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)); position(0)
        }
        private val viewportWidth = width
        private val viewportHeight = height

        init {
            try {
                check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 0))
                val attrs = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142, 1, EGL14.EGL_NONE)
                val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
                val count = IntArray(1)
                check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] == 1)
                val config = requireNotNull(configs[0])
                context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                window = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
                check(context != EGL14.EGL_NO_CONTEXT && window != EGL14.EGL_NO_SURFACE)
                check(EGL14.eglMakeCurrent(display, window, window, context))
                val textures = IntArray(1)
                GLES20.glGenTextures(1, textures, 0)
                texture = textures[0]
                check(texture != 0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                program = link(VERTEX, FRAGMENT)
                val source = SurfaceTexture(texture)
                textureSource = source
                source.setDefaultBufferSize(width, height)
                source.setOnFrameAvailableListener({ available = true }, handler)
                inputSurface = Surface(source)
            } catch (error: Throwable) {
                close()
                throw error
            }
        }

        fun draw(presentationNs: Long) {
            val source = requireNotNull(textureSource)
            if (available) {
                available = false
                source.updateTexImage()
                source.getTransformMatrix(matrix)
                hasFrame = true
            }
            if (!hasFrame) return
            GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
            GLES20.glUseProgram(program)
            val position = GLES20.glGetAttribLocation(program, "position")
            val texCoord = GLES20.glGetAttribLocation(program, "texCoord")
            val transform = GLES20.glGetUniformLocation(program, "texMatrix")
            check(position >= 0 && texCoord >= 0 && transform >= 0)
            coordinates.position(0)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, coordinates)
            coordinates.position(2)
            GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 16, coordinates)
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glEnableVertexAttribArray(texCoord)
            GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "image"), 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
            check(EGLExt.eglPresentationTimeANDROID(display, window, presentationNs))
            check(EGL14.eglSwapBuffers(display, window))
        }

        override fun close() {
            if (::inputSurface.isInitialized) inputSurface.release()
            textureSource?.setOnFrameAvailableListener(null)
            textureSource?.release()
            textureSource = null
            if (program != 0) GLES20.glDeleteProgram(program)
            if (texture != 0) GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(display)
            }
        }

        private fun link(vertex: String, fragment: String): Int {
            fun shader(type: Int, code: String): Int {
                val id = GLES20.glCreateShader(type)
                GLES20.glShaderSource(id, code)
                GLES20.glCompileShader(id)
                val result = IntArray(1)
                GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, result, 0)
                if (result[0] == 0) { GLES20.glDeleteShader(id); error("Unable to compile relay shader") }
                return id
            }
            val v = shader(GLES20.GL_VERTEX_SHADER, vertex)
            var f = 0
            try {
                f = shader(GLES20.GL_FRAGMENT_SHADER, fragment)
                val id = GLES20.glCreateProgram()
                GLES20.glAttachShader(id, v)
                GLES20.glAttachShader(id, f)
                GLES20.glLinkProgram(id)
                val result = IntArray(1)
                GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, result, 0)
                if (result[0] == 0) { GLES20.glDeleteProgram(id); error("Unable to link relay shader") }
                return id
            } finally {
                GLES20.glDeleteShader(v)
                if (f != 0) GLES20.glDeleteShader(f)
            }
        }

        private companion object {
            const val VERTEX = "attribute vec4 position; attribute vec4 texCoord; uniform mat4 texMatrix; varying vec2 uv; void main(){ gl_Position=position; uv=(texMatrix*texCoord).xy; }"
            const val FRAGMENT = "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 uv; uniform samplerExternalOES image; void main(){ gl_FragColor=texture2D(image,uv); }"
        }
    }

    companion object {
        fun open(output: Surface, width: Int, height: Int, frameRate: Int, onFailure: () -> Unit): ScreenFrameRelay {
            require(width in 128..4096 && height in 128..4096 && frameRate in 1..120)
            val relay = ScreenFrameRelay(output, width, height, frameRate, onFailure)
            if (!relay.ready.await(5_000, TimeUnit.MILLISECONDS) || relay.failed || relay.state == null) {
                relay.stop()
                error("Unable to start screen frame relay")
            }
            return relay
        }
    }
}
