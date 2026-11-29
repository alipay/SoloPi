package com.alipay.pi.testing

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.repository.ScreenRecordingRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** Holds the device-action lease until the system consent page has closed. */
@Singleton
class ScreenRecordingConsentCoordinator @Inject constructor(
    gate: TestOperationGate,
    private val repository: ScreenRecordingRepository
) {
    private val leases = ScreenConsentLease(gate)
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun launch(context: Context, sessionId: String, config: ScreenRecordingConfig) {
        val epoch = leases.reserve(sessionId) ?: error("Screen capture consent unavailable while an Agent session or live control is active")
        scheduleExpiry(sessionId, epoch)
        try { ScreenRecordingConsentActivity.start(context, sessionId, config) }
        catch (error: Exception) { leases.abortUnattached(sessionId); throw error }
    }

    internal fun attach(sessionId: String, owner: Any): Boolean = leases.attach(sessionId, owner)
    internal fun detach(sessionId: String, owner: Any, changingConfiguration: Boolean) {
        leases.detach(sessionId, owner, changingConfiguration)?.let { scheduleExpiry(sessionId, it) }
    }

    private fun scheduleExpiry(id: String, epoch: Long) {
        handler.postDelayed({
            if (leases.expire(id, epoch)) scope.launch {
                repository.failPending(id, "permission_ui_unavailable", "Screen capture permission page did not open")
            }
        }, 10_000L)
    }
}
