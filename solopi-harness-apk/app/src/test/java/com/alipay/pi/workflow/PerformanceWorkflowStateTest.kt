package com.alipay.pi.workflow

import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PerformanceWorkflowStateTest {
    @Test fun startAndStopOnlyAcceptTheirExpectedStates() {
        val session = PerformanceSessionEntity(id = "session", name = "test", targetPackage = "com.example.app", sampleIntervalMs = 1000)
        val gson = Gson()
        assertNull(performanceWorkflowStateFailure(session, PerformanceSessionStatus.RUNNING, gson))
        assertNull(performanceWorkflowStateFailure(session.copy(status = PerformanceSessionStatus.COMPLETED), PerformanceSessionStatus.COMPLETED, gson))
        for (status in listOf(PerformanceSessionStatus.FAILED, PerformanceSessionStatus.INTERRUPTED)) {
            assertFalse(performanceWorkflowStateFailure(session.copy(status = status), PerformanceSessionStatus.RUNNING, gson)!!.success)
            val result = performanceWorkflowStateFailure(session.copy(status = status, errorMsg = "cleanup failed"), PerformanceSessionStatus.COMPLETED, gson)!!
            assertFalse(result.success)
            assertEquals("PERFORMANCE_SESSION_FAILED", result.errorCode)
            assertEquals(status, result.data.getAsJsonObject("session").get("status").asString)
            assertEquals("cleanup failed", result.data.getAsJsonObject("session").get("errorMsg").asString)
        }
        assertFalse(performanceWorkflowStateFailure(session.copy(status = PerformanceSessionStatus.COMPLETED), PerformanceSessionStatus.RUNNING, gson)!!.success)
    }
}
