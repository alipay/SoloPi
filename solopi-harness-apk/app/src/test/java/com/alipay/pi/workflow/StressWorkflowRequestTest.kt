package com.alipay.pi.workflow

import com.alipay.pi.testing.PerformanceStressConfig
import com.alipay.pi.testing.PerformanceStressLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StressWorkflowRequestTest {
    private val limits = PerformanceStressLimits(maxCpuWorkers = 4, maxMemoryMb = 64)

    @Test fun acceptsSourceParametersAndDefaultDuration() {
        assertEquals(
            StressWorkflowRequest.Start("session-1", PerformanceStressConfig(25, 2, 32, 60)),
            StressWorkflowRequestParser.parse(mapOf("action" to "start", "sessionId" to "session-1", "cpuCount" to "2", "cpuPercent" to "25", "memory" to "32"), limits)
        )
        assertEquals(StressWorkflowRequest.Status, StressWorkflowRequestParser.parse(mapOf("action" to "status"), limits))
        assertEquals(StressWorkflowRequest.Stop("session-1"), StressWorkflowRequestParser.parse(mapOf("action" to "stop", "sessionId" to "session-1"), limits))
    }

    @Test fun rejectsInvalidOrUnboundedRequestsBeforeResourcesAreTouched() {
        val cases = listOf(
            mapOf("action" to "start", "cpuCount" to "1") to "missing_session_id",
            mapOf("action" to "stop", "sessionId" to "a\nb") to "invalid_session_id",
            mapOf("action" to "start", "sessionId" to "s", "cpuCount" to "2147483648") to "invalid_stress_value",
            mapOf("action" to "start", "sessionId" to "s", "cpuCount" to "1", "cpuPercent" to "0") to "invalid_stress_value",
            mapOf("action" to "start", "sessionId" to "s", "memory" to "65") to "invalid_stress_value",
            mapOf("action" to "start", "sessionId" to "s", "memory" to "1", "durationSec" to "1801") to "invalid_stress_value",
            mapOf("action" to "unknown") to "unsupported_action"
        )
        cases.forEach { (parameters, expectedCode) ->
            val error = assertThrows(StressWorkflowRequestException::class.java) { StressWorkflowRequestParser.parse(parameters, limits) }
            assertEquals(expectedCode, error.code)
        }
    }
}
