package com.alipay.pi.ui.chat

import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.builtin.SecondaryDisplayTools
import com.alipay.pi.skill.builtin.WECHAT_INPUT_POSITION_INVALID
import com.alipay.pi.skill.builtin.WECHAT_INPUT_POSITION_REOBSERVE
import com.alipay.pi.skill.builtin.cropScreenshotId
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest

internal enum class SecondaryOcrOutcome {
    COMPLETE, PARTIAL, WINDOW_UNAVAILABLE, SCREEN_CHANGED, FRAME_UNAVAILABLE,
    FRAME_STALE, OCR_TIMEOUT, OCR_FAILED, NO_TEXT, DISPLAY_UNAVAILABLE,
    IMAGE_UNAVAILABLE, INVALID_RESULT, TOOL_ERROR,
}

/** Bounded categories only: never expose tool arguments, OCR text, or exception strings. */
internal enum class WechatOperationFailure { RECIPIENT, INPUT_CONNECTION, INPUT_UNCERTAIN, SEND_UNCERTAIN, TITLE, WINDOW, INPUT_AREA, OTHER }

/** Stops repeated observations that cannot safely inspect the display, without limiting successful OCR. */
internal class SecondaryOcrLoopGuard(
    private val nowMillis: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private var failureCount = 0
    private var lastFailureAt = 0L
    private var observationFailed = false
    private var blockedActions = 0
    private var canOpenApp = false
    private var appLaunchAttempted = false
    private var appLaunchAt: Long? = null
    private data class OcrLineSignature(val textHash: List<Byte>, val centerX: Int, val centerY: Int)

    private var lastOcrSignature: List<OcrLineSignature>? = null
    private var sameOcrCount = 0
    private var lastOcrAt = 0L
    private var warnRepeatedOcr = false
    private var lastRecordedOcr = false
    private var lastRecordedNestedOcr = false
    private var lastOutcome: SecondaryOcrOutcome? = null
    private var recoveryCropId: String? = null
    var inputUncertain = false
        private set
    var wechatInputConnectionUnavailable = false
        private set
    var wechatRecipientUnverified = false
        private set
    var wechatOperationFailure: WechatOperationFailure? = null
        private set
    private var unseenInputSubmitted = false
    private var observationRequiredAfterInput = false
    private var recentWechatScreenshotRequired = false
    private var wechatWriteScreenshotRequired = false

    fun lastObservationOutcome(): SecondaryOcrOutcome? = lastOutcome

    /** Forget screen observations, but retain the no-repeat guards for previously submitted input. */
    fun onTakeoverReturned() {
        observationFailed = false
        blockedActions = 0
        canOpenApp = false
        appLaunchAttempted = false
        appLaunchAt = null
        lastOutcome = null
        recoveryCropId = null
        lastRecordedOcr = false
        lastRecordedNestedOcr = false
        reset()
        resetOcr()
    }

    fun blockedResult(toolName: String, toolCallId: String, arguments: JsonObject? = null): ToolResult? {
        if (wechatOperationFailure != null) return ToolResult(toolCallId,
            "The WeChat operation failed. Stop this task; do not use another tool to continue or retry.", isError = true)
        if (toolName == "run_tool_batch" && !isIndependentBatch(arguments)) return ToolResult(
            toolCallId,
            "Invalid batch or secondary display tool in batch. Call display tools individually.",
            isError = true
        )
        if (toolName == "run_tool_batch") return null
        if (wechatWriteScreenshotRequired && toolName == WECHAT_WRITE_TOOL) {
            blockedActions++
            return ToolResult(toolCallId,
                """{"success":false,"status":"$WECHAT_INPUT_POSITION_REOBSERVE","message":"尚未输入正文。请先调用 secondary_screenshot 重新观察键盘上方的输入框。"}""",
                isError = true)
        }
        if (wechatInputConnectionUnavailable && (SecondaryDisplayTools.isAlias(toolName) ||
                SecondaryDisplayTools.aliasFor(toolName) != null || toolName.startsWith("secondary_wechat_")) &&
            toolName !in OBSERVATIONS) return ToolResult(toolCallId,
            "WeChat input connection is unavailable. Stop this task; check the secondary display input focus setting before starting a new conversation.",
            isError = true)
        if (unseenInputSubmitted && (toolName in INPUT_TOOLS ||
                toolName in setOf("secondary_wechat_prepare_message", "secondary_wechat_write_message"))) {
            return ToolResult(toolCallId,
                "Input was already submitted. Do not input again; inspect the target field before continuing.", isError = true)
        }
        if (inputUncertain && (SecondaryDisplayTools.isAlias(toolName) ||
                SecondaryDisplayTools.aliasFor(toolName) != null || toolName.startsWith("secondary_wechat_")) &&
            toolName !in OBSERVATIONS) return ToolResult(toolCallId,
            "Secondary input could not be verified and may have changed the field. Input and send actions are stopped; inspect the field before continuing.",
            isError = true)
        if (observationRequiredAfterInput && (SecondaryDisplayTools.isAlias(toolName) ||
                SecondaryDisplayTools.aliasFor(toolName) != null || toolName.startsWith("secondary_wechat_")) &&
            toolName !in OBSERVATIONS) return ToolResult(toolCallId,
            "Input appeared on screen but the target field is not verified. Observe the field before any further action.",
            isError = true)
        if (recentWechatScreenshotRequired && toolName !in OBSERVATIONS &&
            (SecondaryDisplayTools.isAlias(toolName) || SecondaryDisplayTools.aliasFor(toolName) != null ||
                toolName in WECHAT_OPERATION_TOOLS)) {
            blockedActions++
            return ToolResult(toolCallId,
                "请先调用 secondary_screenshot 查看完整的微信画面。目标在最近会话中时直接打开该行；看清列表且确认目标不在当前画面后才使用搜索。",
                isError = true)
        }
        if (!SecondaryDisplayTools.isAlias(toolName) && SecondaryDisplayTools.aliasFor(toolName) == null) return null
        if (!observationFailed || toolName in OBSERVATIONS) return null
        if (acceptsCropRecovery() && toolName in COORDINATE_CLICKS &&
            recoveryCropId != null && arguments?.let(::cropScreenshotId) == recoveryCropId) {
            recoveryCropId = null
            return null
        }
        if (canOpenApp && toolName in OPEN_APP_TOOLS) {
            canOpenApp = false
            appLaunchAttempted = true
            return null
        }
        if (toolName in OPEN_APP_TOOLS && isWaitingForLaunchedApp(nowMillis())) {
            return ToolResult(toolCallId,
                "The app was already opened. Wait for its secondary display window and observe again; do not reopen it.",
                isError = true)
        }
        blockedActions++
        val recovery = if (acceptsCropRecovery()) {
            SCREEN_CHANGE_RECOVERY
        } else {
            "Use secondary_read_screen_text to revalidate the display; do not guess or retry the action."
        }
        return ToolResult(toolCallId,
            "Secondary display observation failed (${lastOutcome?.name ?: "UNKNOWN"}). This action was not executed. $recovery",
            isError = true)
    }

    private fun acceptsCropRecovery(): Boolean =
        lastOutcome == SecondaryOcrOutcome.SCREEN_CHANGED || lastOutcome == SecondaryOcrOutcome.OCR_TIMEOUT

    fun shouldStopAfterBlockedAction(): Boolean = blockedActions >= MAX_FAILURES

    fun prepareScreenshot(call: ToolCall): ToolCall {
        if ((!recentWechatScreenshotRequired && !wechatWriteScreenshotRequired) ||
            call.name !in SCREENSHOT_TOOLS || !call.arguments.has("region")) return call
        // A screenshot covering the entire display is still recorded as a crop when region is present.
        return call.copy(arguments = call.arguments.deepCopy().apply { remove("region") })
    }

    fun record(toolName: String, result: ToolResult, arguments: JsonObject? = null): Boolean {
        warnRepeatedOcr = false
        lastRecordedOcr = toolName in OCR_TOOLS
        lastRecordedNestedOcr = false
        if (toolName in SCREENSHOT_TOOLS) {
            val frame = if (result.isError) null else runCatching {
                JsonParser.parseString(result.content).asJsonObject.takeIf {
                    it.get("success")?.asBoolean == true && it.get("coordinate_space")?.asString == "image_pixels"
                }
            }.getOrNull()
            if (acceptsCropRecovery()) recoveryCropId = frame?.let(::cropScreenshotId)
            val fullScreenshot = frame != null && !frame.has("crop_id") &&
                !frame.get("observation_id")?.asString.isNullOrBlank() &&
                frame.get("message")?.asString?.startsWith("data:image/png;base64,") == true
            if (fullScreenshot && (recentWechatScreenshotRequired || wechatWriteScreenshotRequired)) {
                recentWechatScreenshotRequired = false
                wechatWriteScreenshotRequired = false
                blockedActions = 0
            }
        }
        if (toolName == WECHAT_RECENT_OBSERVATION) {
            val status = runCatching { JsonParser.parseString(result.content).asJsonObject.get("status")?.asString }.getOrNull()
            when (status) {
                "visible_candidates_unavailable", "no_visible_candidate", "visible_candidates_ambiguous" ->
                    recentWechatScreenshotRequired = true
            }
        }
        if (toolName in WECHAT_OPERATION_TOOLS) {
            val json = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull()
            val succeeded = runCatching { json?.get("success")?.asBoolean }.getOrNull()
            if (result.isError || succeeded == false) {
                val status = runCatching { json?.get("status")?.asString }.getOrNull()
                if (toolName == WECHAT_WRITE_TOOL && status == WECHAT_INPUT_POSITION_REOBSERVE) {
                    wechatWriteScreenshotRequired = true
                    return false
                }
                wechatOperationFailure = when {
                    status == "recipient_unverified" -> WechatOperationFailure.RECIPIENT
                    status == "input_connection_unavailable" -> WechatOperationFailure.INPUT_CONNECTION
                    status == "send_rejected" -> WechatOperationFailure.OTHER
                    toolName == "secondary_wechat_send_prepared" -> WechatOperationFailure.SEND_UNCERTAIN
                    status?.contains("contact_title_unrecognized_or_ambiguous") == true -> WechatOperationFailure.TITLE
                    status in setOf("input_focus_changed", "window_changed", "wechat_window_unavailable", "secondary_display_unavailable") -> WechatOperationFailure.WINDOW
                    status in setOf(WECHAT_INPUT_POSITION_INVALID, "input_point_outside_draft") ||
                        status?.startsWith("输入区域") == true -> WechatOperationFailure.INPUT_AREA
                    toolName == WECHAT_WRITE_TOOL -> WechatOperationFailure.INPUT_UNCERTAIN
                    else -> WechatOperationFailure.OTHER
                }
                wechatRecipientUnverified = wechatOperationFailure == WechatOperationFailure.RECIPIENT
                wechatInputConnectionUnavailable = wechatOperationFailure == WechatOperationFailure.INPUT_CONNECTION
                return true
            }
        }
        if (toolName in INPUT_TOOLS) {
            val input = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull()
            val submitted = runCatching { input?.get("action_submitted")?.asBoolean == true }.getOrDefault(false)
            val possiblySubmitted = runCatching { input?.get("action_may_have_been_submitted")?.asBoolean == true }.getOrDefault(false)
            if (submitted || possiblySubmitted) {
                unseenInputSubmitted = true
                val matched = !result.isError && runCatching {
                    input?.get("success")?.asBoolean == true && input.get("verification")?.asString == "screen_match" &&
                        input.get("field_verified")?.asBoolean == false
                }.getOrDefault(false)
                if (!matched) {
                    inputUncertain = true
                    return true
                }
                observationRequiredAfterInput = true
            }
        }
        if (toolName in INPUT_TOOLS && runCatching {
                val json = JsonParser.parseString(result.content).asJsonObject
                json.get("success")?.asBoolean == false && json.get("input_reason")?.asString == "NOT_CONFIRMED"
            }.getOrDefault(false)) {
            inputUncertain = true
            return true
        }
        if (toolName !in OCR_TOOLS) {
            if (toolName in OPEN_APP_TOOLS) appLaunchAttempted = true
            if (toolName in OPEN_APP_TOOLS && !result.isError && runCatching {
                    JsonParser.parseString(result.content).asJsonObject.get("success")?.asBoolean == true
                }.getOrDefault(false)) {
                appLaunchAt = nowMillis()
                canOpenApp = false
                reset()
                if (arguments?.get("package_name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                        ?.asString == WECHAT_PACKAGE) {
                    recentWechatScreenshotRequired = true
                }
            }
            if (!result.isError && toolName !in OBSERVATIONS &&
                (SecondaryDisplayTools.isAlias(toolName) || SecondaryDisplayTools.aliasFor(toolName) != null)) {
                val succeeded = runCatching {
                    JsonParser.parseString(result.content).asJsonObject.get("success")?.asBoolean
                }.getOrNull()
                if (succeeded != false) resetOcr()
            }
            // Some actions return a fresh OCR observation in the same result. Apply the
            // same completeness checks as an explicit read so an earlier failure cannot
            // block coordinates from the new screen, and a failed/partial observation
            // cannot make those coordinates actionable. Never rewrite the action result.
            if (!result.isError && toolName in ACTIONS_WITH_OCR) {
                val action = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull()
                val observation = runCatching {
                    if (action?.get("success")?.asBoolean != true) null
                    else action.get("post_action_observation")?.takeIf { it.isJsonObject }?.asJsonObject
                }.getOrNull()
                if (observation != null) {
                    val shouldStop = record("secondary_read_screen_text", ToolResult(result.toolCallId, observation.toString()))
                    // withObservationHint operates on the top-level tool result, not this nested OCR.
                    lastRecordedOcr = false
                    lastRecordedNestedOcr = true
                    warnRepeatedOcr = false
                    return shouldStop
                }
            }
            return false
        }

        recoveryCropId = null
        val json = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull()
        val success = !result.isError && runCatching {
            json?.get("success")?.asBoolean == true && json.get("method")?.asString == "local_ocr" &&
                json.get("status")?.asString == "complete" && json.get("lines")?.isJsonArray == true &&
                json.getAsJsonArray("lines").size() > 0 && (json.get("width")?.asInt ?: 0) > 0 &&
                (json.get("height")?.asInt ?: 0) > 0 && json.get("ui_tree")?.isJsonPrimitive == true &&
                json.get("ui_tree").asJsonPrimitive.isString && json.getAsJsonArray("lines").all { line ->
                    line.isJsonObject && line.asJsonObject.get("text")?.let {
                        it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isNotBlank()
                    } == true && line.asJsonObject.get("bounds")?.let { bounds ->
                        bounds.isJsonArray && bounds.asJsonArray.size() == 4 &&
                            bounds.asJsonArray.all { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                    } == true
                }
        }.getOrDefault(false)
        val isWindowFailure = runCatching {
            json?.get("success")?.asBoolean == false && json.get("message")?.asString == WINDOW_FAILURE
        }.getOrDefault(false)
        if (success) {
            // A crop can identify one target but cannot establish that the entire screen,
            // including the input and current conversation, is safe after a prior failure.
            if (runCatching { json?.get("ocr_scope")?.asString == "region" }.getOrDefault(false)) {
                resetOcr()
                return false
            }
            observationRequiredAfterInput = false
            lastOutcome = SecondaryOcrOutcome.COMPLETE
            observationFailed = false
            blockedActions = 0
            canOpenApp = false
            appLaunchAttempted = false
            appLaunchAt = null
            reset()
            val now = nowMillis()
            val signature = ocrSignature(requireNotNull(json))
            sameOcrCount = if (signature != null && sameOcrScreen(lastOcrSignature, signature) && now >= lastOcrAt &&
                now - lastOcrAt <= WINDOW_MILLIS) sameOcrCount + 1 else 1
            lastOcrSignature = signature
            lastOcrAt = now
            warnRepeatedOcr = signature != null && sameOcrCount >= MAX_SAME_OCR
            return false
        }
        lastOutcome = failureOutcome(json, result)
        resetOcr()
        observationFailed = true
        if (!isWindowFailure && lastOutcome != SecondaryOcrOutcome.SCREEN_CHANGED) {
            val message = runCatching { json?.get("message")?.asString }.getOrNull()
            canOpenApp = !appLaunchAttempted && message in LAUNCH_RECOVERABLE_FAILURES
            reset()
            return false
        }

        val now = nowMillis()
        val noWindows = runCatching { json?.get("reason")?.asString == "no_windows" }.getOrDefault(false)
        canOpenApp = noWindows && !appLaunchAttempted
        if (noWindows && isWaitingForLaunchedApp(now)) return false
        if (failureCount == 0 || now < lastFailureAt || now - lastFailureAt > WINDOW_MILLIS) {
            failureCount = 0
        }
        failureCount++
        lastFailureAt = now
        return failureCount >= MAX_FAILURES
    }

    fun withObservationHint(result: ToolResult): ToolResult {
        if ((lastRecordedOcr || lastRecordedNestedOcr) && acceptsCropRecovery()) {
            val json = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull() ?: return result
            json.addProperty("recovery_hint", SCREEN_CHANGE_RECOVERY)
            return result.copy(content = json.toString())
        }
        if (lastRecordedNestedOcr && lastOutcome == SecondaryOcrOutcome.PARTIAL) {
            val action = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull() ?: return result
            val observation = action.get("post_action_observation")?.takeIf { it.isJsonObject }?.asJsonObject ?: return result
            observation.addProperty("success", false)
            observation.addProperty("actionable", false)
            observation.addProperty("observation_failure_reason", SecondaryOcrOutcome.PARTIAL.name)
            observation.addProperty("warning", "OCR is incomplete; recognized text is informational only and must not be used for coordinate actions. Re-observe before acting.")
            return result.copy(content = action.toString())
        }
        if (lastRecordedOcr && lastOutcome == SecondaryOcrOutcome.PARTIAL) {
            val json = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull() ?: return result
            json.addProperty("success", false)
            json.addProperty("actionable", false)
            json.addProperty("observation_failure_reason", SecondaryOcrOutcome.PARTIAL.name)
            json.addProperty("warning", "OCR is incomplete; recognized text is informational only and must not be used for coordinate actions. Re-observe before acting.")
            return result.copy(content = json.toString(), isError = true)
        }
        if (!warnRepeatedOcr) return result
        val json = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull() ?: return result
        json.addProperty("repeated_observation_hint", "The same screen text has been observed repeatedly. Avoid redundant reads; if waiting for a change, use an appropriate wait before observing again.")
        return result.copy(content = json.toString())
    }

    private fun failureOutcome(json: JsonObject?, result: ToolResult): SecondaryOcrOutcome {
        val status = runCatching { json?.get("status")?.asString }.getOrNull()
        if (status == "partial") return SecondaryOcrOutcome.PARTIAL
        val message = runCatching { json?.get("message")?.asString }.getOrNull()
        return when (message) {
            WINDOW_FAILURE -> SecondaryOcrOutcome.WINDOW_UNAVAILABLE
            "Screen changed during text recognition; observe again" -> SecondaryOcrOutcome.SCREEN_CHANGED
            "No fresh secondary display frame; observe again" -> SecondaryOcrOutcome.FRAME_UNAVAILABLE
            "Secondary display frame is stale; observe again" -> SecondaryOcrOutcome.FRAME_STALE
            "Text recognition timed out", "Post-action OCR timed out" -> SecondaryOcrOutcome.OCR_TIMEOUT
            "Text recognition failed" -> SecondaryOcrOutcome.OCR_FAILED
            "No readable text; screen may be blank or protected" -> SecondaryOcrOutcome.NO_TEXT
            "Secondary display is unavailable" -> SecondaryOcrOutcome.DISPLAY_UNAVAILABLE
            "Cannot prepare protected screen image" -> SecondaryOcrOutcome.IMAGE_UNAVAILABLE
            else -> if (result.isError) SecondaryOcrOutcome.TOOL_ERROR else SecondaryOcrOutcome.INVALID_RESULT
        }
    }

    /** Keep only hashes and relative positions; window metadata and small OCR jitter are not page changes. */
    private fun ocrSignature(json: JsonObject): List<OcrLineSignature>? = runCatching {
        val width = json.get("width").asInt
        val height = json.get("height").asInt
        val digest = MessageDigest.getInstance("SHA-256")
        json.getAsJsonArray("lines").map { item ->
            val line = item.asJsonObject
            val text = line.get("text").asString.trim().replace(WHITESPACE, " ")
            val bounds = line.getAsJsonArray("bounds")
            val left = bounds[0].asInt
            val top = bounds[1].asInt
            val right = bounds[2].asInt
            val bottom = bounds[3].asInt
            require(text.isNotEmpty() && left >= 0 && top >= 0 && right <= width && bottom <= height &&
                right > left && bottom > top)
            OcrLineSignature(digest.digest(text.toByteArray(Charsets.UTF_8)).toList(),
                ((left.toLong() + right) * POSITION_SCALE / (2L * width)).toInt(),
                ((top.toLong() + bottom) * POSITION_SCALE / (2L * height)).toInt())
        }
    }.getOrNull()

    private fun sameOcrScreen(previous: List<OcrLineSignature>?, current: List<OcrLineSignature>): Boolean {
        if (previous == null || previous.size != current.size) return false
        val remaining = previous.toMutableList()
        for (line in current) {
            val match = remaining.indices.filter { index ->
                val candidate = remaining[index]
                candidate.textHash == line.textHash &&
                    kotlin.math.abs(candidate.centerX - line.centerX) <= POSITION_TOLERANCE &&
                    kotlin.math.abs(candidate.centerY - line.centerY) <= POSITION_TOLERANCE
            }.minByOrNull { index ->
                val candidate = remaining[index]
                kotlin.math.abs(candidate.centerX - line.centerX) + kotlin.math.abs(candidate.centerY - line.centerY)
            } ?: return false
            remaining.removeAt(match)
        }
        return true
    }

    private fun isIndependentBatch(arguments: JsonObject?): Boolean {
        val calls = arguments?.get("tool_calls")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        if (calls.size() == 0) return false
        return calls.all { element ->
            if (!element.isJsonObject) return@all false
            val call = element.asJsonObject
            val nameValue = call.get("name")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?: return@all false
            val name = nameValue.asString
            val args = call.get("arguments")
            name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) &&
                name != "run_tool_batch" && !name.startsWith("phone_") && !name.startsWith("secondary_") &&
                (args == null || args.isJsonObject)
        }
    }

    private fun isWaitingForLaunchedApp(now: Long): Boolean = appLaunchAt?.let {
        now >= it && now - it < APP_LAUNCH_GRACE_MILLIS
    } == true

    private fun reset() {
        failureCount = 0
        lastFailureAt = 0L
    }

    private fun resetOcr() {
        lastOcrSignature = null
        sameOcrCount = 0
        lastOcrAt = 0L
        warnRepeatedOcr = false
    }

    private companion object {
        const val MAX_FAILURES = 3
        const val MAX_SAME_OCR = 4
        const val WINDOW_MILLIS = 30_000L
        const val APP_LAUNCH_GRACE_MILLIS = 15_000L
        const val POSITION_SCALE = 1_000
        const val POSITION_TOLERANCE = 20
        val WHITESPACE = Regex("\\s+")
        const val WINDOW_FAILURE = "Cannot safely inspect all secondary display windows"
        const val SCREEN_CHANGE_RECOVERY = "Wait for the screen to settle and read again. If the rest of the page keeps moving, take a fresh screenshot to locate the target, then call secondary_screenshot with a region tightly enclosing that unique target. Click only using the new crop ID, image dimensions and crop bounds. Never reuse old coordinates."
        val LAUNCH_RECOVERABLE_FAILURES = setOf(
            "No fresh secondary display frame; observe again",
            "Secondary display frame is stale; observe again",
            "No readable text; screen may be blank or protected"
        )
        val OCR_TOOLS = setOf("secondary_read_screen_text", "phone_read_screen_text")
        val SCREENSHOT_TOOLS = setOf("secondary_screenshot", "phone_screenshot")
        val COORDINATE_CLICKS = setOf("secondary_click", "phone_click")
        const val WECHAT_PACKAGE = "com.tencent.mm"
        const val WECHAT_RECENT_OBSERVATION = "secondary_wechat_observe_visible_contact"
        const val WECHAT_WRITE_TOOL = "secondary_wechat_write_message"
        val WECHAT_OPERATION_TOOLS = setOf("secondary_wechat_prepare_message", WECHAT_WRITE_TOOL,
            "secondary_wechat_adopt_draft", "secondary_wechat_send_prepared")
        val INPUT_TOOLS = setOf("secondary_input_text", "phone_input_text", "secondary_input_text_at", "phone_input_text_at")
        val OPEN_APP_TOOLS = setOf("secondary_open_app", "phone_open_app")
        val ACTIONS_WITH_OCR = OPEN_APP_TOOLS + setOf("secondary_click", "phone_click")
        val OBSERVATIONS = OCR_TOOLS + SCREENSHOT_TOOLS + setOf(
            WECHAT_RECENT_OBSERVATION, "secondary_wait", "phone_wait",
            "secondary_get_ui_tree", "phone_get_ui_tree", "secondary_get_element", "phone_get_element",
            "secondary_list_apps", "phone_list_apps", "secondary_wait_for_element", "phone_wait_for_element",
            "secondary_find_image", "phone_find_image", "secondary_assert_image", "phone_assert_image"
        )
    }
}
