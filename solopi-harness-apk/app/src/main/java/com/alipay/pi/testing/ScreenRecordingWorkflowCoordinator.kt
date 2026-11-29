package com.alipay.pi.testing

import android.content.Context
import android.os.SystemClock
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class ScreenRecordingWorkflowCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: ScreenRecordingRepository,
    private val commands: ScreenRecordingCommandCoordinator,
    private val consent: ScreenRecordingConsentCoordinator
) {
    private data class Session(val externalId: String, val recordingId: String, val requestedAt: Long,
                               val config: ScreenRecordingConfig, var stopping: Boolean = false)
    private val mutex = Mutex()
    private var session: Session? = null

    suspend fun execute(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult = mutex.withLock {
        val action = params["action"]
        // Code security: the transport is set by a protected app component, never URI data.
        if ((action == "start" || action == "stop") && !protectedCaller) {
            return@withLock failure("mutation_transport_required", "Screen recording changes require the protected ADB transport")
        }
        when (action) {
            "status" -> success(snapshot())
            "start" -> start(params)
            "stop" -> stop(params["sessionId"])
            else -> failure("unsupported_action", "Unsupported screen-record action")
        }
    }

    private suspend fun start(params: Map<String, String>): SoloPiWorkflowResult {
        val externalId = params["sessionId"]
        if (externalId == null || !SESSION_ID.matches(externalId)) return failure("invalid_session_id", "Invalid sessionId")
        val config = try { config(params) } catch (error: IllegalArgumentException) {
            return failure("invalid_screen_record_config", error.message ?: "Invalid recording configuration")
        }
        if (repository.activeSession() != null) return failure("screen_record_conflict", "A screen recording is already active", snapshot())
        val recording = try { repository.reserve(config) } catch (_: IllegalStateException) {
            return failure("screen_record_conflict", "A screen recording is already active", snapshot())
        }
        val current = Session(externalId, recording.id, recording.createdAtMs, config)
        session = current
        try { consent.launch(context, recording.id, config) }
        catch (_: Exception) {
            repository.failPending(recording.id, "permission_ui_unavailable", "Unable to show screen capture permission")
            return failure("permission_ui_unavailable", "Unable to show screen capture permission", snapshot())
        }
        return success(snapshot())
    }

    private suspend fun stop(externalId: String?): SoloPiWorkflowResult {
        val current = session ?: return failure("session_mismatch", "Screen recording sessionId does not match")
        if (current.externalId != externalId) return failure("session_mismatch", "Screen recording sessionId does not match", snapshot())
        val stored = repository.getSession(current.recordingId)
            ?: return failure("recording_not_found", "Screen recording is unavailable")
        if (stored.status !in ACTIVE || current.stopping) return success(snapshot())
        try {
            // Code security: stop uses the server-generated repository ID bound to this session.
            if (!commands.stop(current.recordingId)) return failure("recording_not_found", "Screen recording is unavailable")
            current.stopping = true
        } catch (_: Exception) { return failure("screen_record_stop_failed", "Unable to stop screen recording", snapshot()) }
        return success(snapshot())
    }

    private fun snapshot(): JsonObject {
        val current = session
        val recording = current?.let { repository.getSession(it.recordingId) }
        val phase = when (recording?.status) {
            null -> if (current == null) "idle" else "failed"
            ScreenRecordingStatus.PENDING_PERMISSION -> "pending-user-confirmation"
            ScreenRecordingStatus.STARTING -> if (current.stopping) "stopping" else "starting"
            ScreenRecordingStatus.RECORDING -> if (current.stopping) "stopping" else "recording"
            ScreenRecordingStatus.COMPLETED, ScreenRecordingStatus.CANCELLED -> "stopped"
            ScreenRecordingStatus.FAILED, ScreenRecordingStatus.INTERRUPTED -> "failed"
        }
        return JsonObject().apply {
            addProperty("kind", "screen-recording")
            addProperty("sessionId", current?.externalId)
            addProperty("state", phase)
            addProperty("recording", phase == "recording")
            addProperty("active", phase in setOf("pending-user-confirmation", "starting", "recording", "stopping"))
            addProperty("terminal", phase == "stopped" || phase == "failed")
            addProperty("userActionRequired", phase == "pending-user-confirmation")
            if (phase == "pending-user-confirmation") addProperty("requiredUserAction", "Confirm the Android MediaProjection system dialog")
            current?.let {
                addProperty("resolution", "${it.config.outputWidth}x${it.config.outputHeight}")
                addProperty("width", it.config.outputWidth)
                addProperty("height", it.config.outputHeight)
                addProperty("bitrateKbps", it.config.bitrateKbps)
                addProperty("frameRate", it.config.frameRate)
                addProperty("durationSec", it.config.maxDurationSeconds)
                addProperty("requestedAt", it.requestedAt)
            }
            addProperty("startedAt", recording?.startedAtMs)
            addProperty("finishedAt", recording?.endedAtMs)
            val elapsed = recording?.startedElapsedRealtimeMs?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
            addProperty("durationMs", recording?.durationMs ?: if (phase == "recording" || phase == "stopping") elapsed else null)
            addProperty("outputPath", recording?.videoPath?.takeIf { recording.status == ScreenRecordingStatus.COMPLETED })
            addProperty("fileSize", recording?.videoSizeBytes)
            addProperty("autoStopped", recording?.stopReason == "max_duration")
            addProperty("cancelledBeforeStart", recording?.status == ScreenRecordingStatus.CANCELLED)
            addProperty("error", recording?.errorMessage)
        }
    }

    private fun config(params: Map<String, String>): ScreenRecordingConfig {
        val rawResolution = params["resolution"].orEmpty().ifEmpty { "720x480" }
        val match = RESOLUTION.matchEntire(rawResolution) ?: throw IllegalArgumentException("resolution must use WIDTHxHEIGHT format")
        fun number(key: String, default: Int): Int = params[key].orEmpty().ifEmpty { default.toString() }.toIntOrNull()
            ?: throw IllegalArgumentException("$key must be an integer")
        return ScreenRecordingConfig(name = "Scheme screen recording", outputWidth = match.groupValues[1].toInt(),
            outputHeight = match.groupValues[2].toInt(), bitrateKbps = number("bitrateKbps", 2500),
            frameRate = number("frameRate", 30), maxDurationSeconds = number("durationSec", 300)).validated()
    }

    private fun success(data: JsonObject) = SoloPiWorkflowResult(true, "screen-record", data.get("state").asString, "Screen recording status", data = data)
    private fun failure(code: String, message: String, data: JsonObject = JsonObject()) =
        SoloPiWorkflowResult(false, "screen-record", "failed", message, code, data)

    private companion object {
        val SESSION_ID = Regex("^[A-Za-z0-9._-]{1,128}$")
        val RESOLUTION = Regex("^(\\d{3,4})x(\\d{3,4})$")
        val ACTIVE = setOf(ScreenRecordingStatus.PENDING_PERMISSION, ScreenRecordingStatus.STARTING, ScreenRecordingStatus.RECORDING)
    }
}
