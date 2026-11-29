package com.alipay.pi.data.repository

import android.app.Activity
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.testing.ScreenRecordingCommandCoordinator
import com.google.gson.Gson
import java.util.UUID
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenRecordingConsentRaceInstrumentedTest {
    @Test fun cancelBeforeConsentRejectsLateGrant() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecording") == "1")
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repository = ScreenRecordingRepository(context, Gson())
        val coordinator = ScreenRecordingCommandCoordinator(context, repository)
        val id = "consent-cancel-${UUID.randomUUID()}"
        try {
            repository.reserve(ScreenRecordingConfig(name = "Consent cancellation test"), id)
            assertTrue(coordinator.stop(id))
            assertFalse(coordinator.grant(id, Activity.RESULT_OK, Intent()))
            assertEquals(ScreenRecordingStatus.CANCELLED, repository.getSession(id)?.status)
            assertFalse(repository.createVideoFile(id).exists())
        } finally { repository.delete(id) }
    }

    @Test fun failedSessionCannotBeClaimedOrMarkedRecording() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecording") == "1")
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repository = ScreenRecordingRepository(context, Gson())
        val id = "consent-failed-${UUID.randomUUID()}"
        try {
            repository.reserve(ScreenRecordingConfig(name = "Consent failed test"), id)
            assertTrue(repository.failPending(id, "timeout", "test timeout"))
            assertFalse(repository.claimPermission(id))
            try {
                repository.markRecording(id, File(context.filesDir, "unused.mp4"), 100, 100, 1, 1)
                fail("A terminal session must not start recording")
            } catch (_: IllegalStateException) { }
        } finally { repository.delete(id) }
    }

    @Test fun claimedSessionIsInterruptedOnRepositoryRecovery() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecording") == "1")
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val id = "consent-recovery-${UUID.randomUUID()}"
        val repository = ScreenRecordingRepository(context, Gson())
        repository.reserve(ScreenRecordingConfig(name = "Consent recovery test"), id)
        assertTrue(repository.claimPermission(id))
        val recovered = ScreenRecordingRepository(context, Gson())
        try {
            assertEquals(ScreenRecordingStatus.INTERRUPTED, recovered.getSession(id)?.status)
            assertFalse(recovered.claimPermission(id))
        } finally { recovered.delete(id) }
    }

    @Test fun timeoutAndConsentHaveExactlyOneWinner() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecording") == "1")
        val repository = ScreenRecordingRepository(ApplicationProvider.getApplicationContext(), Gson())
        repeat(12) {
            val id = "consent-race-${UUID.randomUUID()}"
            try {
                repository.reserve(ScreenRecordingConfig(name = "Consent race test"), id)
                val (claimed, failed) = coroutineScope {
                    val claim = async(Dispatchers.Default) { repository.claimPermission(id) }
                    val timeout = async(Dispatchers.Default) { repository.failPending(id, "timeout", "test timeout") }
                    claim.await() to timeout.await()
                }
                assertNotEquals(claimed, failed)
                assertEquals(if (claimed) ScreenRecordingStatus.STARTING else ScreenRecordingStatus.FAILED,
                    repository.getSession(id)?.status)
                assertFalse(repository.claimPermission(id))
                assertFalse(repository.failPending(id, "late", "late failure"))
            } finally {
                repository.getSession(id)?.let {
                    if (it.status == ScreenRecordingStatus.STARTING) repository.markFailed(id, "test_cleanup", "test cleanup")
                    repository.delete(id)
                }
            }
        }
    }
}
