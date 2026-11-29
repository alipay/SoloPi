package com.alipay.pi.data.repository

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenRecordingRepositoryInstrumentedTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearStorage()
    }

    @After
    fun tearDown() = clearStorage()

    @Test
    fun terminalRecordingRetainsArtifactDigestAcrossRepositoryRestart() = runBlocking {
        val repository = ScreenRecordingRepository(context, Gson())
        val session = repository.reserve(ScreenRecordingConfig(name = "launch"), "recording-1")
        val file = repository.createVideoFile(session.id).apply { writeBytes("fake-mp4-payload".toByteArray()) }
        assertEquals(true, repository.claimPermission(session.id))
        repository.markRecording(session.id, file, 1080, 2400, 1_000L, 5_000L)
        repository.markAction(session.id, elapsedRealtimeMs = 5_123L)
        repository.finish(session.id, ScreenRecordingStatus.COMPLETED, "manual", 500L, file)

        val reloaded = ScreenRecordingRepository(context, Gson()).getSession(session.id)
        assertEquals(ScreenRecordingStatus.COMPLETED, reloaded?.status)
        assertEquals(123L, reloaded?.actionOffsetMs)
        assertEquals(file.length(), reloaded?.videoSizeBytes)
        assertEquals(64, reloaded?.videoSha256?.length)
        assertNotNull(reloaded?.videoPath)
    }

    @Test
    fun activeRecordingBecomesInterruptedAfterRepositoryRestart() = runBlocking {
        val repository = ScreenRecordingRepository(context, Gson())
        repository.reserve(ScreenRecordingConfig(name = "restart"), "recording-2")

        val recovered = ScreenRecordingRepository(context, Gson()).getSession("recording-2")
        assertEquals(ScreenRecordingStatus.INTERRUPTED, recovered?.status)
        assertEquals("controller_restarted", recovered?.errorCode)
    }

    private fun clearStorage() {
        File(context.filesDir, "screen_recordings").deleteRecursively()
        context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?.let { File(it, "screen-recordings") }
            ?.deleteRecursively()
    }
}
