package com.alipay.pi.skill.builtin

import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerformanceSessionStateTest {
    @Test fun startRequiresRunningAndStopRequiresCompleted() {
        val session = PerformanceSessionEntity(id = "test-session", name = "test", targetPackage = "com.example.app", sampleIntervalMs = 3000L)
        assertNull(performanceSessionStateError(session, PerformanceSessionStatus.RUNNING))
        assertNull(performanceSessionStateError(session.copy(status = PerformanceSessionStatus.COMPLETED), PerformanceSessionStatus.COMPLETED))
        for (status in listOf(PerformanceSessionStatus.FAILED, PerformanceSessionStatus.INTERRUPTED)) {
            val failed = session.copy(status = status, errorMsg = "collector unavailable")
            assertTrue(performanceSessionStateError(failed, PerformanceSessionStatus.RUNNING)!!.contains("collector unavailable"))
            val error = performanceSessionStateError(failed, PerformanceSessionStatus.COMPLETED)!!
            assertTrue(error.contains("test-session"))
            assertTrue(error.contains(status))
        }
        assertTrue(performanceSessionStateError(session.copy(status = PerformanceSessionStatus.COMPLETED), PerformanceSessionStatus.RUNNING)!!.contains("completed"))
    }
}
