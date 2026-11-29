package com.alipay.pi.testing

import android.content.Context
import com.alipay.pi.workflow.SoloPiWorkflowResult
import com.alipay.pi.workflow.StressWorkflowRequest
import com.alipay.pi.workflow.StressWorkflowRequestException
import com.alipay.pi.workflow.StressWorkflowRequestParser
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** In-process protocol state; device resources remain owned by the foreground service. */
@Singleton
class StressWorkflowCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val controller: PerformanceStressController
) {
    private data class Session(
        val id: String,
        val generation: Long,
        val config: PerformanceStressConfig,
        val requestedAt: Long,
        var stopping: Boolean = false,
        var terminal: String? = null,
        var finishedAt: Long? = null,
        var error: String? = null
    )

    private val mutex = Mutex()
    private var session: Session? = null

    suspend fun execute(params: Map<String, String>, protectedCaller: Boolean): SoloPiWorkflowResult = mutex.withLock {
        val action = params["action"]
        // Code security: do not derive trusted transport from any URI parameter.
        if ((action == "start" || action == "stop") && !protectedCaller) {
            return@withLock fail("mutation_transport_required", "Stress changes require the protected ADB transport")
        }
        val request = try { StressWorkflowRequestParser.parse(params, controller.limits) }
        catch (error: StressWorkflowRequestException) { return@withLock fail(error.code, error.message.orEmpty()) }
        when (request) {
            StressWorkflowRequest.Status -> ok(snapshot())
            is StressWorkflowRequest.Start -> start(request)
            is StressWorkflowRequest.Stop -> stop(request)
        }
    }

    private fun start(request: StressWorkflowRequest.Start): SoloPiWorkflowResult {
        snapshot()
        // Code security: reserve atomically before dispatching the service command.
        val lease = PerformanceStressService.gate.reserve(request.sessionId)
            ?: return fail("stress_conflict", "A stress session is already active", snapshot())
        val candidate = Session(request.sessionId, lease.generation, request.config, System.currentTimeMillis())
        session = candidate
        try {
            PerformanceStressService.startReserved(context, request.config, lease)
        } catch (_: Exception) {
            PerformanceStressService.gate.release(lease.generation)
            candidate.terminal = "failed"
            candidate.error = "Unable to start stress service"
            candidate.finishedAt = System.currentTimeMillis()
            return fail("stress_start_failed", candidate.error!!, snapshot())
        }
        return ok(snapshot())
    }

    private fun stop(request: StressWorkflowRequest.Stop): SoloPiWorkflowResult {
        val current = session ?: return fail("session_mismatch", "Stress sessionId does not match")
        if (current.id != request.sessionId) return fail("session_mismatch", "Stress sessionId does not match", snapshot())
        snapshot()
        if (current.terminal != null || current.stopping) return ok(snapshot())
        // Code security: only the lease for this session may be submitted to the service.
        val lease = PerformanceStressService.gate.requestStop(request.sessionId)
            ?: return fail("stress_not_active", "Stress session is not active", snapshot())
        if (lease.generation != current.generation) {
            PerformanceStressService.gate.undoStop(lease.generation)
            return fail("session_mismatch", "Stress session has changed", snapshot())
        }
        current.stopping = true
        try { PerformanceStressService.stopReserved(context, lease) }
        catch (_: Exception) {
            PerformanceStressService.gate.undoStop(lease.generation)
            current.stopping = false
            return fail("stress_stop_failed", "Unable to stop stress service", snapshot())
        }
        return ok(snapshot())
    }

    private fun snapshot(): JsonObject {
        val record = session
        val observed = controller.state.value
        val lease = PerformanceStressService.gate.current()
        val matches = record != null && observed.config == record.config &&
            ((observed.startedAtMs ?: observed.stoppedAtMs ?: 0L) >= record.requestedAt)
        if (record != null && record.terminal == null && lease?.generation != record.generation) {
            record.terminal = if (matches && observed.error != null) "failed" else if (record.stopping || matches) "stopped" else "failed"
            record.finishedAt = if (matches) observed.stoppedAtMs else System.currentTimeMillis()
            record.error = if (matches) observed.error else if (record.stopping) null else "Stress service did not start"
        }
        val phase = when {
            record == null -> "idle"
            record.terminal != null -> record.terminal!!
            record.stopping -> "stopping"
            matches && observed.active -> "running"
            else -> "starting"
        }
        return JsonObject().apply {
            addProperty("kind", "stress")
            addProperty("sessionId", record?.id)
            addProperty("state", phase)
            addProperty("active", phase in setOf("starting", "running", "stopping"))
            addProperty("terminal", phase == "stopped" || phase == "failed")
            addProperty("cpuCount", record?.config?.cpuWorkers)
            addProperty("cpuPercent", record?.config?.cpuPercent)
            addProperty("memory", record?.config?.memoryMb)
            addProperty("durationSec", record?.config?.durationSeconds)
            addProperty("targetCpuCount", record?.config?.cpuWorkers)
            add("activeCpuCount", null)
            addProperty("targetMemoryMb", record?.config?.memoryMb)
            addProperty("actualMemoryMb", if (matches) observed.allocatedMemoryMb else null)
            addProperty("startedAt", if (matches) observed.startedAtMs else null)
            addProperty("finishedAt", record?.finishedAt)
            addProperty("error", record?.error)
        }
    }

    private fun ok(data: JsonObject) = SoloPiWorkflowResult(true, "stress", data.get("state").asString, "Stress status", data = data)
    private fun fail(code: String, message: String, data: JsonObject = JsonObject()) =
        SoloPiWorkflowResult(false, "stress", "failed", message, code, data)
}
