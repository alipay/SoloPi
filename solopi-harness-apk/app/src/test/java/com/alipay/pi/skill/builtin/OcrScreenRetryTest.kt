package com.alipay.pi.skill.builtin

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrScreenRetryTest {
    @Test fun activeScreenshotFallbackDoesNotBypassActionRelativeFreshness() {
        assertTrue(canUseActiveOcrScreenshot(0L, -1L))
        assertFalse(canUseActiveOcrScreenshot(1L, -1L))
        assertFalse(canUseActiveOcrScreenshot(0L, 0L))
        assertTrue(isFreshActiveOcrScreenshot(101L, 100L, 102L))
        assertFalse(isFreshActiveOcrScreenshot(99L, 100L, 102L))
        assertFalse(isFreshActiveOcrScreenshot(103L, 100L, 102L))
        assertFalse(isFreshActiveOcrScreenshot(100L, 100L, 2_101L))
    }
    @Test fun noWindowsProvidesLaunchHintWithoutClaimingScreenIsEmpty() {
        val payload = ocrWindowFailurePayload("no_windows")
        assertFalse(payload.get("success").asBoolean)
        assertEquals("no_windows", payload.get("reason").asString)
        assertTrue(payload.get("hint").asString.contains("If the target app has not been opened"))
    }

    @Test fun inaccessibleWindowsDoNotSuggestLaunchingAnApp() {
        val payload = ocrWindowFailurePayload("application_root_unavailable")
        assertEquals("application_root_unavailable", payload.get("reason").asString)
        assertFalse(payload.has("hint"))
    }

    @Test fun frameProducedDuringTapSurvivesCallbackWhileOlderFrameIsRejected() {
        val tapStarted = 100L
        val callbackAt = 150L
        assertFalse(isOcrFrameEligible(99L, 4L, tapStarted, -1L))
        assertTrue(isOcrFrameEligible(125L, 5L, tapStarted, -1L))
        assertFalse(isOcrFrameEligible(125L, 5L, callbackAt, -1L))
    }

    @Test fun postPasteFrameMustMeetTimestampAndGenerationBarriers() {
        assertFalse(isOcrFrameEligible(199L, 8L, 200L, 7L))
        assertFalse(isOcrFrameEligible(200L, 7L, 200L, 7L))
        assertTrue(isOcrFrameEligible(200L, 8L, 200L, 7L))
    }

    @Test fun changedScreenIsRetriedUntilAnObservationCompletes() = runBlocking {
        var attempts = 0
        val pauses = mutableListOf<Long>()
        val result = retryOcrScreenChanges(pause = { pauses.add(it) }) {
            attempts++
            if (attempts == 3) "stable" else null
        }
        assertEquals("stable", result)
        assertEquals(3, attempts)
        assertEquals(listOf(250L, 500L), pauses)
    }

    @Test fun repeatedlyChangingScreenStopsAfterThreeAttempts() = runBlocking {
        var attempts = 0
        var pauses = 0
        val result = retryOcrScreenChanges<String>(pause = { pauses++ }) {
            attempts++
            null
        }
        assertNull(result)
        assertEquals(3, attempts)
        assertEquals(2, pauses)
    }

    @Test fun terminalFailureIsReturnedWithoutRetry() = runBlocking {
        var attempts = 0
        val result = retryOcrScreenChanges(pause = { error("must not retry") }) {
            attempts++
            "unavailable"
        }
        assertEquals("unavailable", result)
        assertEquals(1, attempts)
    }
}
