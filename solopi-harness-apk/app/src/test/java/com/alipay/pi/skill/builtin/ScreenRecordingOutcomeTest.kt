package com.alipay.pi.skill.builtin

import com.alipay.pi.data.model.ScreenRecordingAnalysis
import com.alipay.pi.data.model.ScreenRecordingAnalysisOutcome
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingSession
import com.alipay.pi.data.model.ScreenRecordingStatus
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenRecordingOutcomeTest {
    @Test fun failedOrInterruptedRecordingAndInconclusiveAnalysisAreNotSuccessful() {
        val session = ScreenRecordingSession(id = "recording-id", config = ScreenRecordingConfig(), status = ScreenRecordingStatus.COMPLETED)
        assertNull(screenRecordingTerminalError(session))
        for (status in listOf(ScreenRecordingStatus.FAILED, ScreenRecordingStatus.INTERRUPTED, ScreenRecordingStatus.CANCELLED)) {
            val message = screenRecordingTerminalError(session.copy(status = status, errorMessage = "encoder failed"))!!
            assertTrue(message.contains("recording-id"))
            assertTrue(message.contains("encoder failed"))
        }
        val analysis = ScreenRecordingAnalysis(ScreenRecordingAnalysisOutcome.INCONCLUSIVE, 0, null, null, null, null,
            100, 50, 2, 0.2, 3, reason = "no_visual_change")
        assertTrue(legacyRecordingAnalysisError(session.id, analysis)!!.contains("no_visual_change"))
        assertNull(legacyRecordingAnalysisError(session.id, analysis.copy(outcome = ScreenRecordingAnalysisOutcome.COMPLETED)))
    }
}
