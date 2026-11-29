package com.alipay.pi.testing

import android.content.Context
import android.content.ContextWrapper
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES20
import android.os.SystemClock
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingAnalysis
import com.alipay.pi.data.model.ScreenRecordingAnalysisOutcome
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.google.gson.Gson
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Synthetic video and uniquely owned storage only; does not capture the device screen. */
@RunWith(AndroidJUnit4::class)
class VideoAnalysisWorkflowInstrumentedTest {
    @Test fun managedVideoAnalysisPreservesSavedMarkerAndEnforcesBoundaries() = runBlocking {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = File(base.cacheDir, "video-analysis-fixture-${UUID.randomUUID()}")
        check(root.mkdir())
        val context = object : ContextWrapper(base) {
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getExternalFilesDir(type: String?): File = File(root, "external").apply { mkdirs() }
        }
        val repository = ScreenRecordingRepository(context, Gson())
        val analyzer = ScreenRecordingAnalyzer(repository)
        val coordinator = VideoAnalysisWorkflowCoordinator(repository, analyzer)
        val id = "fixture-${UUID.randomUUID()}"
        var started = false
        try {
            val session = repository.reserve(ScreenRecordingConfig(name = "synthetic"), id)
            assertTrue(repository.claimPermission(session.id))
            val file = repository.createVideoFile(id)
            val encoder = ScreenVideoEncoder.open(file, 320, 240, 24, 500_000, limitInputRate = false) { }
            try {
                SyntheticRenderer(encoder.inputSurface).use { renderer ->
                    val baseNs = System.nanoTime()
                    repeat(120) { i ->
                        renderer.draw(baseNs + i * 1_000_000_000L / 24, i >= 48)
                        SystemClock.sleep(4)
                    }
                }
            } finally { assertTrue("Synthetic encoding failed", encoder.finish().successful) }
            repository.markRecording(id, file, 320, 240, 1_000L, 10_000L)
            repository.markAction(id, elapsedRealtimeMs = 10_200L)
            repository.finish(id, ScreenRecordingStatus.COMPLETED, "fixture", 5_000L, file)
            val request = mapOf("action" to "start", "requestId" to "video-test", "videoPath" to file.absolutePath,
                "actionOffsetMs" to "1000", "differenceThreshold" to "0.02")
            assertEquals("adb_required", coordinator.execute(request, false).errorCode)
            assertEquals("invalid_parameter", coordinator.execute(request + mapOf("requestId" to "outside", "videoPath" to "/sdcard/unowned.mp4"), true).errorCode)
            assertEquals("invalid_parameter", coordinator.execute(request + mapOf("requestId" to "nan", "differenceThreshold" to "NaN"), true).errorCode)
            assertEquals("analysis_not_found", coordinator.execute(mapOf("action" to "status", "requestId" to "missing"), false).errorCode)
            val initial = coordinator.execute(request, true)
            assertTrue(initial.success)
            started = true
            assertEquals("video-test", initial.data.get("requestId").asString)
            val retry = coordinator.execute(request + ("videoPath" to "/sdcard/not-used.mp4"), true)
            assertEquals("video-test", retry.data.get("requestId").asString)
            val terminal = withTimeoutOrNull(30_000) {
                while (true) {
                    val status = coordinator.execute(mapOf("action" to "status", "requestId" to "video-test"), false)
                    if (status.data.get("terminal")?.asBoolean == true) return@withTimeoutOrNull status
                    delay(50)
                }
                @Suppress("UNREACHABLE_CODE") null
            }
            assertNotNull("Analysis did not finish", terminal)
            assertTrue("Analysis failed: ${terminal!!.data}", terminal.success)
            assertEquals("completed", terminal.status)
            assertTrue(terminal.data.get("firstResponseTimeMs").asLong in 500L..1_500L)
            assertTrue(terminal.data.get("visualResponseTimeMs").asLong >= terminal.data.get("firstResponseTimeMs").asLong)
            val saved = requireNotNull(repository.getSession(id))
            assertEquals(200L, saved.actionOffsetMs)
            assertNull(saved.analysis)

            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val held = VideoAnalysisWorkflowCoordinator(repository, VideoAnalysisRunner { _, offset, threshold ->
                entered.complete(Unit)
                release.await()
                ScreenRecordingAnalysis(ScreenRecordingAnalysisOutcome.COMPLETED, offset, offset + 100, offset + 250,
                    100, 250, offset + 500, 50, 10, threshold, 3)
            })
            val pending = request + ("requestId" to "held")
            try {
                assertTrue(held.execute(pending, true).success)
                entered.await()
                val busy = held.execute(request + ("requestId" to "other"), true)
                assertEquals("analysis_busy", busy.errorCode)
                assertEquals("held", busy.data.get("activeRequestId").asString)
                assertEquals("analyzing", held.execute(mapOf("action" to "status", "requestId" to "held"), false).status)
                assertEquals("analysis_busy", held.execute(request + ("requestId" to "other"), true).errorCode)
                repeat(40) { index ->
                    val invalid = request + mapOf("requestId" to "invalid-$index", "videoPath" to "/sdcard/not-managed.mp4")
                    assertEquals("invalid_parameter", held.execute(invalid, true).errorCode)
                }
                assertEquals("analyzing", held.execute(mapOf("action" to "status", "requestId" to "held"), false).status)
            } finally { release.complete(Unit) }
            assertNotNull(withTimeoutOrNull(5_000) {
                while (true) {
                    val result = held.execute(mapOf("action" to "status", "requestId" to "held"), false)
                    if (result.status == "completed") return@withTimeoutOrNull result
                    delay(20)
                }
                @Suppress("UNREACHABLE_CODE") null
            })
        } finally {
            val finished = if (started) withTimeoutOrNull(30_000) {
                while (coordinator.execute(mapOf("action" to "status", "requestId" to "video-test"), false)
                        .data.get("terminal")?.asBoolean != true) delay(50)
                true
            } == true else true
            if (finished) {
                repository.getSession(id)?.takeIf { it.status !in setOf(ScreenRecordingStatus.PENDING_PERMISSION,
                    ScreenRecordingStatus.STARTING, ScreenRecordingStatus.RECORDING) }?.let { repository.delete(id) }
                root.deleteRecursively()
            }
        }
    }

    private class SyntheticRenderer(surface: Surface) : AutoCloseable {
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
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            window = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, window, window, context))
        }
        fun draw(timestampNs: Long, white: Boolean) {
            val value = if (white) 1f else 0f
            GLES20.glClearColor(value, value, value, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            check(EGLExt.eglPresentationTimeANDROID(display, window, timestampNs))
            check(EGL14.eglSwapBuffers(display, window))
        }
        override fun close() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, window); EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread(); EGL14.eglTerminate(display)
        }
    }
}
