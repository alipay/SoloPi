package com.alipay.pi.testing

import android.content.Context
import android.content.Intent
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes the one-time permission handoff with session-specific cancellation. */
@Singleton
class ScreenRecordingCommandCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: ScreenRecordingRepository
) {
    private val mutex = Mutex()

    suspend fun grant(id: String, resultCode: Int, data: Intent): Boolean = mutex.withLock {
        // Code security: a terminal or superseded session cannot consume the projection grant.
        if (!repository.claimPermission(id)) return@withLock false
        try {
            ScreenRecordingService.start(context, id, resultCode, data)
            true
        } catch (error: Exception) {
            repository.markFailed(id, "service_start_failed", error.message ?: "Unable to start screen recording")
            false
        }
    }

    suspend fun stop(id: String): Boolean = mutex.withLock {
        val session = repository.getSession(id) ?: return@withLock false
        when (session.status) {
            ScreenRecordingStatus.PENDING_PERMISSION -> repository.cancelPending(id)
            ScreenRecordingStatus.STARTING, ScreenRecordingStatus.RECORDING -> {
                ScreenRecordingService.stop(context, id)
                true
            }
            else -> true
        }
    }
}
