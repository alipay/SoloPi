package com.alipay.pi.skill.builtin

import com.google.gson.JsonObject
import kotlinx.coroutines.delay

internal fun ocrWindowFailurePayload(reason: String): JsonObject = JsonObject().apply {
    addProperty("success", false)
    addProperty("message", "Cannot safely inspect all secondary display windows")
    addProperty("method", "unavailable")
    addProperty("reason", reason)
    if (reason == "no_windows") {
        addProperty("hint", "No secondary display windows are currently reported. If the target app has not been opened, launch it on the secondary display first; otherwise stop and report that the window is unavailable.")
    }
}

internal enum class OcrObservationFailure {
    DISPLAY_UNAVAILABLE, WINDOWS_UNAVAILABLE, FRAME_UNAVAILABLE, FRAME_STALE,
    IMAGE_UNAVAILABLE, OCR_TIMEOUT, OCR_FAILED, SCREEN_CHANGED, NO_TEXT, OCR_PARTIAL,
}

internal fun isOcrFrameEligible(timestampNanos: Long, generation: Long, minTimestampNanos: Long, minGenerationExclusive: Long): Boolean =
    timestampNanos >= minTimestampNanos && generation > minGenerationExclusive

/** Active screenshots have no ImageReader generation and cannot satisfy action-relative reads. */
internal fun canUseActiveOcrScreenshot(minTimestampNanos: Long, minGenerationExclusive: Long): Boolean =
    minTimestampNanos == 0L && minGenerationExclusive == -1L

internal fun isFreshActiveOcrScreenshot(timestampMillis: Long, requestedAtMillis: Long, nowMillis: Long): Boolean =
    timestampMillis >= requestedAtMillis && nowMillis >= timestampMillis && nowMillis - timestampMillis <= 2_000L

/** Retries only an observation invalidated by a screen change. */
internal suspend fun <T : Any> retryOcrScreenChanges(
    pause: suspend (Long) -> Unit = { delay(it) },
    attempt: suspend () -> T?,
): T? {
    repeat(3) { index ->
        val result = attempt()
        if (result != null) return result
        if (index < 2) pause(250L * (index + 1))
    }
    return null
}
