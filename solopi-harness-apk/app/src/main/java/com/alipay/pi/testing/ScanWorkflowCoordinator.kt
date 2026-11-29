package com.alipay.pi.testing

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.alipay.pi.ui.scanner.ProtocolScanActivity
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ScanWorkflowCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val operationGate: TestOperationGate
) {
    private val gate = ScanSessionGate()
    private val main = Handler(Looper.getMainLooper())
    private var protocolLease: TestOperationGate.PhoneActionLease? = null
    private var manualLease: TestOperationGate.PhoneActionLease? = null

    fun execute(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult {
        val action = params["action"]
        if ((action == "start" || action == "cancel") && !protectedCaller) {
            // Code security: the trusted flag comes only from the DUMP-protected dispatch path.
            return error("mutation_transport_required", "Scan changes require the protected ADB transport")
        }
        return when (action) {
            "status" -> result()
            "start" -> start(params["sessionId"])
            "cancel" -> cancel(params["sessionId"])
            else -> error("unsupported_action", "Unsupported scan action")
        }
    }

    @Synchronized private fun start(id: String?): SoloPiWorkflowResult {
        releaseFinishedProtocolLease()
        releaseExpiredManualLease()
        val lease = operationGate.tryStartPhoneAction()
            ?: return error(if (operationGate.isLiveControlActive()) "device_control_busy" else "agent_session_active",
                "Scan is unavailable while an Agent session or live control is active")
        val started = gate.start(id)
        if (started.errorCode != null) {
            lease.close()
            return error(started.errorCode, when (started.errorCode) {
            "invalid_session_id" -> "A valid sessionId is required"
            "manual_scan_active" -> "A manual scan page is already active"
            "scan_activity_busy" -> "The previous scan page is still closing"
            else -> "A scan session is already active"
            })
        }
        protocolLease = lease
        val sessionId = requireNotNull(id)
        val generation = requireNotNull(started.generation)
        try {
            context.startActivity(Intent(context, ProtocolScanActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(ProtocolScanActivity.EXTRA_SESSION_ID, sessionId)
                .putExtra(ProtocolScanActivity.EXTRA_GENERATION, generation))
            scheduleStartingTimeout(sessionId, generation, requireNotNull(started.timeoutEpoch))
        } catch (_: Exception) {
            gate.fail(sessionId, generation, "Unable to open the scan page")
            releaseFinishedProtocolLease()
        }
        return result()
    }

    @Synchronized private fun cancel(id: String?): SoloPiWorkflowResult {
        val cancelled = gate.cancel(id)
        if (cancelled.errorCode != null) return error(cancelled.errorCode, when (cancelled.errorCode) {
            "invalid_session_id" -> "A valid sessionId is required"
            "session_mismatch" -> "The scan sessionId does not match the active or latest session"
            else -> "The scan session is not active"
        })
        (cancelled.owner as? Activity)?.let(::finishOnMain)
        releaseFinishedProtocolLease()
        return result()
    }

    @Synchronized internal fun acquireManual(owner: Any): Boolean {
        releaseExpiredManualLease()
        if (gate.snapshot().manualScanActive) return gate.acquireManual(owner)
        val lease = operationGate.tryStartPhoneAction() ?: return false
        if (!gate.acquireManual(owner)) { lease.close(); return false }
        manualLease = lease
        return true
    }
    @Synchronized internal fun releaseManual(owner: Any) {
        gate.releaseManual(owner)
        releaseExpiredManualLease()
    }

    private fun releaseExpiredManualLease() {
        if (!gate.snapshot().manualScanActive) {
            manualLease?.close()
            manualLease = null
        }
    }
    internal fun attach(id: String, generation: Long, owner: Activity) = gate.attach(id, generation, owner)
    internal fun ownsActive(id: String, generation: Long, owner: Activity) = gate.ownsActive(id, generation, owner)
    internal fun canUseCamera(id: String, generation: Long, owner: Activity) = gate.canUseCamera(id, generation, owner)
    internal fun permissionRequired(id: String, generation: Long, owner: Activity) = gate.permissionRequired(id, generation, owner)
    internal fun permissionGranted(id: String, generation: Long, owner: Activity) {
        gate.permissionGranted(id, generation, owner)?.let { scheduleStartingTimeout(id, generation, it) }
    }
    internal fun ready(id: String, generation: Long, owner: Activity) = gate.ready(id, generation, owner)
    internal fun background(id: String, generation: Long, owner: Activity) = gate.background(id, generation, owner)
    internal fun foreground(id: String, generation: Long, owner: Activity) {
        gate.foreground(id, generation, owner)?.let { scheduleStartingTimeout(id, generation, it) }
    }
    @Synchronized internal fun fail(id: String, generation: Long, owner: Activity, message: String) {
        gate.fail(id, generation, message, owner)
        releaseFinishedProtocolLease()
    }
    @Synchronized internal fun completed(id: String, generation: Long, owner: Activity, content: String, format: String): Boolean {
        val completed = gate.completed(id, generation, owner, content, format)
        releaseFinishedProtocolLease()
        return completed
    }
    @Synchronized internal fun detach(id: String, generation: Long, owner: Activity, changingConfiguration: Boolean) {
        gate.detach(id, generation, owner, changingConfiguration)?.let { scheduleStartingTimeout(id, generation, it) }
        releaseFinishedProtocolLease()
    }

    private fun scheduleStartingTimeout(id: String, generation: Long, epoch: Long) {
        main.postDelayed({ timeoutStarting(id, generation, epoch) }, START_TIMEOUT_MS)
    }

    @Synchronized private fun timeoutStarting(id: String, generation: Long, epoch: Long) {
        (gate.timeoutStarting(id, generation, epoch) as? Activity)?.let(::finishOnMain)
        releaseFinishedProtocolLease()
    }

    private fun releaseFinishedProtocolLease() {
        val current = gate.snapshot()
        if (!ScanSessionGate.isActive(current.state) && !current.protocolActivityAttached) {
            protocolLease?.close()
            protocolLease = null
        }
    }

    private fun finishOnMain(activity: Activity) {
        main.post { if (!activity.isFinishing && !activity.isDestroyed) activity.finish() }
    }

    private fun result(): SoloPiWorkflowResult {
        val state = gate.snapshot()
        val active = ScanSessionGate.isActive(state.state)
        val required = state.waitingForForeground || state.state == "pending-camera-permission" || state.state == "scanning"
        val data = JsonObject().apply {
            addProperty("kind", "scan"); state.sessionId?.let { addProperty("sessionId", it) }
            addProperty("state", state.state); addProperty("active", active)
            addProperty("terminal", ScanSessionGate.isTerminal(state.state)); addProperty("scanning", state.state == "scanning")
            addProperty("userActionRequired", required)
            if (state.state == "pending-camera-permission") addProperty("requiredUserAction", "Grant camera permission on the device")
            if (state.state == "scanning") addProperty("requiredUserAction", "Aim the camera at a supported code")
            if (state.waitingForForeground) addProperty("requiredUserAction", "Return to the scan page")
            addProperty("manualScanActive", state.manualScanActive); addProperty("protocolActivityAttached", state.protocolActivityAttached)
            if (state.state == "completed") {
                addProperty("content", state.content); addProperty("format", state.format); addProperty("codeType", state.codeType)
            }
            addProperty("contentExecuted", false)
            state.requestedAt?.let { addProperty("requestedAt", it) }
            state.startedAt?.let { addProperty("startedAt", it) }
            state.finishedAt?.let { addProperty("finishedAt", it) }
            if (state.startedAt != null && state.finishedAt != null) addProperty("durationMs", (state.finishedAt - state.startedAt).coerceAtLeast(0))
            if (state.state == "failed") addProperty("error", state.error)
        }
        return SoloPiWorkflowResult(true, "scan", state.state, "Scan session status", data = data)
    }

    private fun error(code: String, message: String) = SoloPiWorkflowResult(false, "scan", "failed", message, code, result().data)

    private companion object { const val START_TIMEOUT_MS = 10_000L }
}
