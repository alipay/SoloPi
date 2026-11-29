package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolResult
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal enum class CoordinateInputStage {
    VALIDATION, INITIAL_TARGET, TOUCH, POST_TOUCH_TARGET, FOCUSED_INPUT,
    BASELINE_OCR, POST_OCR_TARGET, PASTE, POST_PASTE_TARGET, POST_PASTE_OCR,
}

internal enum class CoordinateInputReason {
    CONTROL_UNAVAILABLE, DISPLAY_UNAVAILABLE, INVALID_TEXT, INVALID_PACKAGE,
    METRICS_UNAVAILABLE, INVALID_COORDINATES, POINT_OUTSIDE,
    TOUCH_FAILED, TARGET_CHANGED, VERIFIED, NOT_CONFIRMED,
    OBSERVATION_UNAVAILABLE,
}

/** A screen match proves only that text appeared, not which field received it. */
internal fun submittedUnseenInputResult(id: String, observed: UnseenTextObservation): ToolResult {
    val matched = observed == UnseenTextObservation.OBSERVED_ON_SCREEN
    return ToolResult(id, JsonObject().apply {
        addProperty("success", matched)
        addProperty("action_submitted", true)
        addProperty("method", "adb_display_ocr")
        addProperty("observation", observed.name.lowercase())
        addProperty("verification", if (matched) "screen_match" else "unknown")
        addProperty("field_verified", false)
        addProperty("message", if (matched)
            "Input was submitted and text appeared on screen; the target field is not verified. Do not input again. Observe and verify the field before sending."
        else "Input was submitted but its result is uncertain. Do not input or send again; inspect the field.")
    }.toString(), isError = !matched)
}

/** Submission may have occurred even if the transport or target check failed. */
internal fun uncertainUnseenInputResult(id: String, message: String, submitted: Boolean): ToolResult =
    ToolResult(id, JsonObject().apply {
        addProperty("success", false)
        if (submitted) addProperty("action_submitted", true) else addProperty("action_may_have_been_submitted", true)
        addProperty("field_verified", false)
        addProperty("verification", "unknown")
        addProperty("method", "adb_display_ocr")
        addProperty("message", message)
    }.toString(), isError = true)

/** Diagnostic values are enum constants, never screen content or caller-provided arguments. */
internal fun coordinateInputDiagnostic(
    result: ToolResult,
    stage: CoordinateInputStage,
    reason: Enum<*>,
): ToolResult {
    val json = JsonParser.parseString(result.content).asJsonObject
    json.addProperty("input_stage", stage.name)
    json.addProperty("input_reason", reason.name)
    return result.copy(content = json.toString())
}
