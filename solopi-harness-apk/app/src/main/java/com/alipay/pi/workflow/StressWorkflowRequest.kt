package com.alipay.pi.workflow

import com.alipay.pi.testing.PerformanceStressConfig
import com.alipay.pi.testing.PerformanceStressLimits

/** Validated source-protocol request, without starting or stopping device resources. */
internal sealed interface StressWorkflowRequest {
    data object Status : StressWorkflowRequest
    data class Start(val sessionId: String, val config: PerformanceStressConfig) : StressWorkflowRequest
    data class Stop(val sessionId: String) : StressWorkflowRequest
}

internal class StressWorkflowRequestException(val code: String, message: String) : IllegalArgumentException(message)

internal object StressWorkflowRequestParser {
    fun parse(parameters: Map<String, String>, limits: PerformanceStressLimits): StressWorkflowRequest {
        return when (parameters["action"]) {
            "status" -> StressWorkflowRequest.Status
            "start" -> {
                val id = sessionId(parameters)
                val config = PerformanceStressConfig(
                    cpuPercent = integer(parameters, "cpuPercent", 0),
                    cpuWorkers = integer(parameters, "cpuCount", 0),
                    memoryMb = integer(parameters, "memory", 0),
                    durationSeconds = integer(parameters, "durationSec", 60)
                )
                // Code security: enforce this device's resource bounds before service execution.
                limits.validate(config)?.let { throw StressWorkflowRequestException("invalid_stress_value", it) }
                StressWorkflowRequest.Start(id, config)
            }
            "stop" -> StressWorkflowRequest.Stop(sessionId(parameters))
            else -> throw StressWorkflowRequestException("unsupported_action", "Unsupported stress action")
        }
    }

    private fun sessionId(parameters: Map<String, String>): String {
        val id = parameters["sessionId"]
        if (id.isNullOrEmpty()) throw StressWorkflowRequestException("missing_session_id", "Parameter 'sessionId' is required")
        // Code security: bound untrusted identifiers and exclude control characters.
        if (id.length > 128 || id.any { it.isISOControl() }) {
            throw StressWorkflowRequestException("invalid_session_id", "Parameter 'sessionId' is invalid")
        }
        return id
    }

    private fun integer(parameters: Map<String, String>, key: String, default: Int): Int {
        val raw = parameters[key]
        if (raw.isNullOrEmpty()) return default
        return raw.toIntOrNull() ?: throw StressWorkflowRequestException("invalid_stress_value", "Stress values must be integers")
    }
}
