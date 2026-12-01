package com.alipay.pi.ui.chat

import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.skill.builtin.WECHAT_INPUT_POSITION_INVALID
import com.alipay.pi.skill.builtin.WECHAT_INPUT_POSITION_REOBSERVE
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryOcrLoopGuardTest {
    private val windowFailure = ToolResult("1", """{"success":false,"message":"Cannot safely inspect all secondary display windows","method":"unavailable"}""")
    private val success = fullOcr("visible")
    private val noFrame = ToolResult("1", """{"success":false,"message":"No fresh secondary display frame; observe again"}""")
    private val fullScreenshot = ToolResult("full",
        """{"success":true,"coordinate_space":"image_pixels","observation_id":"frame","message":"data:image/png;base64,AAAA"}""")
    private fun fullOcr(text: String, status: String = "complete") = ToolResult("1", """{"success":true,"method":"local_ocr","status":"$status","width":1080,"height":2400,"ui_tree":"tree","lines":[{"text":"$text","bounds":[1,2,3,4]}]}""")

    private fun actionWithObservation(observation: ToolResult, succeeded: Boolean = true) = ToolResult(
        "action", """{"success":$succeeded,"post_action_observation":${observation.content}}"""
    )

    @Test fun openingWechatRequiresNewScreenshotEvenWithCompleteOcrAndNoListToolCall() {
        for (launch in listOf("secondary_open_app", "phone_open_app")) {
            val guard = SecondaryOcrLoopGuard { 100L }
            val wechat = JsonObject().apply { addProperty("package_name", "com.tencent.mm") }
            guard.record("secondary_screenshot", fullScreenshot)
            guard.record(launch, actionWithObservation(success), wechat)
            guard.record("secondary_read_screen_text", success)
            assertNotNull(guard.blockedResult("secondary_click", "search"))
            assertNotNull(guard.blockedResult("secondary_wechat_adopt_draft", "draft"))
            assertNull(guard.blockedResult("secondary_screenshot", "observe"))
            guard.record("secondary_screenshot", fullScreenshot)
            assertNull(guard.blockedResult("secondary_click", "recent-chat"))
        }
    }

    @Test fun screenshotRecoveryUsesFullFrameEvenWhenModelProvidesRegion() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val wechat = JsonObject().apply { addProperty("package_name", "com.tencent.mm") }
        val fullBoundsAsCrop = JsonParser.parseString(
            """{"region":{"left":0,"top":0,"right":1080,"bottom":2400}}"""
        ).asJsonObject
        val call = ToolCall("screenshot", "secondary_screenshot", fullBoundsAsCrop)
        assertEquals(call, guard.prepareScreenshot(call))

        guard.record("secondary_open_app", actionWithObservation(success), wechat)
        val execution = guard.prepareScreenshot(call)
        assertEquals(call.id, execution.id)
        assertFalse(execution.arguments.has("region"))
        assertTrue(call.arguments.has("region"))
        assertNotNull(guard.blockedResult("secondary_click", "before-observation"))

        guard.record(call.name, fullScreenshot, execution.arguments)
        assertNull(guard.blockedResult("secondary_click", "after-observation"))
        assertEquals(call, guard.prepareScreenshot(call))
    }

    @Test fun failedWechatLaunchAndSuccessfulOtherAppLaunchDoNotRequireScreenshot() {
        val guard = SecondaryOcrLoopGuard { 100L }
        for ((packageName, launched) in listOf("com.tencent.mm" to false, "com.example.app" to true)) {
            val args = JsonObject().apply { addProperty("package_name", packageName) }
            guard.record("secondary_open_app", actionWithObservation(success, launched), args)
            assertNull(guard.blockedResult("secondary_click", "continue"))
        }
    }

    @Test fun inconclusiveRecentWechatObservationRequiresFullScreenshotBeforeNavigation() {
        for (status in listOf("visible_candidates_unavailable", "no_visible_candidate", "visible_candidates_ambiguous")) {
            val guard = SecondaryOcrLoopGuard { 100L }
            guard.record("secondary_wechat_observe_visible_contact", ToolResult("list", """{"status":"$status"}"""))
            assertNotNull(guard.blockedResult("secondary_click", "search"))
            assertNull(guard.blockedResult("secondary_screenshot", "observe"))
            guard.record("secondary_read_screen_text", success)
            val image = """{"success":true,"coordinate_space":"image_pixels","observation_id":"frame","message":"data:image/png;base64,AAAA"}"""
            guard.record("secondary_screenshot", ToolResult("failed", image, isError = true))
            guard.record("secondary_screenshot", ToolResult("crop", image.dropLast(1) + ""","crop_id":"crop"}"""))
            assertNotNull(guard.blockedResult("phone_click", "still-blocked"))
            guard.record("secondary_screenshot", ToolResult("full", image))
            assertNull(guard.blockedResult("secondary_click", "open-chat-or-search"))
            assertFalse(guard.shouldStopAfterBlockedAction())
        }
    }

    @Test fun recentWechatFallbackPreservesIndependentWindowChecks() {
        val guard = SecondaryOcrLoopGuard { 100L }
        guard.record("secondary_wechat_observe_visible_contact", ToolResult("list", """{"status":"visible_candidate"}"""))
        assertNull(guard.blockedResult("secondary_click", "candidate"))
        guard.record("secondary_wechat_observe_visible_contact", ToolResult("list", """{"status":"no_visible_candidate"}"""))
        guard.record("secondary_read_screen_text", windowFailure)
        guard.record("secondary_screenshot", ToolResult("full",
            """{"success":true,"coordinate_space":"image_pixels","observation_id":"frame","message":"data:image/png;base64,AAAA"}"""))
        assertNotNull(guard.blockedResult("secondary_click", "protected-window"))
    }

    @Test fun successfulLaunchObservationClearsEarlierWindowFailure() {
        for (launch in listOf("secondary_open_app", "phone_open_app")) {
            val guard = SecondaryOcrLoopGuard { 100L }
            val empty = ToolResult("empty", """{"success":false,"message":"Cannot safely inspect all secondary display windows","reason":"no_windows"}""")
            guard.record("secondary_read_screen_text", empty)
            assertNotNull(guard.blockedResult("secondary_click", "before"))
            assertNull(guard.blockedResult(launch, "launch"))
            assertFalse(guard.record(launch, actionWithObservation(success)))
            assertEquals(SecondaryOcrOutcome.COMPLETE, guard.lastObservationOutcome())
            assertNull(guard.blockedResult("secondary_click", "after"))
        }
    }

    @Test fun incompletePostActionObservationBlocksFurtherActionsWithoutChangingActionResult() {
        for (click in listOf("secondary_click", "phone_click")) {
            for (observation in listOf(fullOcr("visible", "partial"), noFrame, windowFailure)) {
                val guard = SecondaryOcrLoopGuard { 100L }
                val action = actionWithObservation(observation)
                guard.record(click, action)
                assertNotNull(guard.blockedResult("secondary_click", "blocked"))
                val reported = guard.withObservationHint(action)
                assertFalse(reported.isError)
                val json = JsonParser.parseString(reported.content).asJsonObject
                assertTrue(json.get("success").asBoolean)
                if (observation == fullOcr("visible", "partial")) {
                    val nested = json.getAsJsonObject("post_action_observation")
                    assertFalse(nested.get("success").asBoolean)
                    assertFalse(nested.get("actionable").asBoolean)
                    assertEquals("PARTIAL", nested.get("observation_failure_reason").asString)
                }
                guard.record("secondary_read_screen_text", success)
                assertNull(guard.blockedResult("secondary_click", "recovered"))
            }
        }
    }

    @Test fun failedOrUnrelatedActionCannotClearPriorObservationFailure() {
        for ((name, action) in listOf(
            "secondary_open_app" to actionWithObservation(success, succeeded = false),
            "secondary_click" to actionWithObservation(success).copy(isError = true),
            "get_current_time" to actionWithObservation(success)
        )) {
            val guard = SecondaryOcrLoopGuard { 100L }
            guard.record("secondary_read_screen_text", windowFailure)
            guard.record(name, action)
            assertEquals(SecondaryOcrOutcome.WINDOW_UNAVAILABLE, guard.lastObservationOutcome())
            assertNotNull(guard.blockedResult("secondary_click", "blocked"))
        }
    }

    @Test fun uncertainInputStopsAndCannotBeClearedByReadingAgain() {
        for (name in listOf("secondary_input_text", "phone_input_text", "secondary_input_text_at", "phone_input_text_at")) {
            val guard = SecondaryOcrLoopGuard { 100L }
            val uncertain = ToolResult("1", """{"success":false,"input_reason":"NOT_CONFIRMED","message":"Text input could not be verified; inspect before retrying"}""")
            assertTrue(guard.record(name, uncertain))
            assertTrue(guard.inputUncertain)
            assertNull(guard.blockedResult("secondary_read_screen_text", "observe"))
            guard.record("secondary_read_screen_text", success)
            for (action in listOf("secondary_input_text", "secondary_click", "secondary_wechat_send_prepared")) {
                assertNotNull(guard.blockedResult(action, "blocked"))
            }
        }
    }

    @Test fun missingWechatInputConnectionStopsTaskAndCannotBeBypassedByObservation() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val failure = ToolResult("focus", """{"success":false,"status":"input_connection_unavailable","message":"Input connection unavailable"}""", isError = true)
        assertTrue(guard.record("secondary_wechat_prepare_message", failure))
        assertTrue(guard.wechatInputConnectionUnavailable)
        guard.record("secondary_read_screen_text", success)
        for (action in listOf("secondary_click", "phone_click", "secondary_input_text_at", "phone_input_text", "secondary_wechat_prepare_message", "secondary_wechat_send_prepared")) {
            assertNotNull(guard.blockedResult(action, "blocked"))
        }
        assertNotNull(guard.blockedResult("secondary_read_screen_text", "observe"))
        assertFalse(SecondaryOcrLoopGuard { 100L }.wechatInputConnectionUnavailable)
    }

    @Test fun unrelatedWechatPrepareFailureDoesNotClaimMissingConnection() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val failure = ToolResult("focus", """{"success":false,"status":"window_changed"}""", isError = true)
        assertTrue(guard.record("secondary_wechat_prepare_message", failure))
        assertFalse(guard.wechatInputConnectionUnavailable)
        assertEquals(WechatOperationFailure.WINDOW, guard.wechatOperationFailure)
    }

    @Test fun unverifiedRecipientImmediatelyStopsAndBlocksFurtherTools() {
        for (tool in listOf("secondary_wechat_prepare_message", "secondary_wechat_adopt_draft")) {
            val guard = SecondaryOcrLoopGuard { 100L }
            val failure = ToolResult("recipient", """{"success":false,"status":"recipient_unverified","message":"Recipient could not be verified"}""", isError = true)
            assertTrue(guard.record(tool, failure))
            assertTrue(guard.wechatRecipientUnverified)
            guard.record("secondary_read_screen_text", success)
            for (next in listOf("secondary_click", "phone_input_text", "secondary_wechat_send_prepared", "secondary_read_screen_text", "run_tool_batch", "get_current_time")) {
                assertNotNull(guard.blockedResult(next, "blocked"))
            }
        }
        val unrelated = SecondaryOcrLoopGuard { 100L }
        assertFalse(unrelated.record("secondary_wechat_prepare_message", ToolResult("ok", """{"success":true,"status":"recipient_unverified"}""")))
        assertFalse(unrelated.wechatRecipientUnverified)
    }

    @Test fun eachWechatOperationFailureStopsAndDoesNotExposeRawDetails() {
        val cases = listOf(
            "secondary_wechat_prepare_message" to WechatOperationFailure.OTHER,
            "secondary_wechat_adopt_draft" to WechatOperationFailure.OTHER,
            "secondary_wechat_write_message" to WechatOperationFailure.INPUT_UNCERTAIN,
            "secondary_wechat_send_prepared" to WechatOperationFailure.SEND_UNCERTAIN,
        )
        for ((tool, expected) in cases) {
            val guard = SecondaryOcrLoopGuard { 100L }
            val failed = ToolResult("operation", """{"success":false,"status":"user-supplied-private-detail"}""", isError = true)
            assertTrue(guard.record(tool, failed))
            assertEquals(expected, guard.wechatOperationFailure)
            for (next in listOf("secondary_click", "secondary_input_text", "phone_click", "run_tool_batch", "get_current_time")) {
                val blocked = guard.blockedResult(next, "blocked")
                assertNotNull(blocked)
                assertFalse(blocked!!.content.contains("user-supplied-private-detail"))
            }
        }
        val malformed = SecondaryOcrLoopGuard { 100L }
        assertTrue(malformed.record("secondary_wechat_send_prepared", ToolResult("error", "exception", isError = true)))
        assertEquals(WechatOperationFailure.SEND_UNCERTAIN, malformed.wechatOperationFailure)
    }

    @Test fun successfulWechatOperationsAndUnrelatedFailuresContinue() {
        val guard = SecondaryOcrLoopGuard { 100L }
        for (tool in listOf("secondary_wechat_prepare_message", "secondary_wechat_write_message", "secondary_wechat_adopt_draft", "secondary_wechat_send_prepared")) {
            assertFalse(guard.record(tool, ToolResult("ok", """{"success":true,"status":"completed"}""")))
            assertNull(guard.wechatOperationFailure)
        }
        assertFalse(guard.record("get_current_time", ToolResult("error", "failed", isError = true)))
        assertNull(guard.blockedResult("secondary_click", "continue"))
    }

    @Test fun knownWechatFailuresHaveBoundedUserFacingCategories() {
        for ((status, expected) in listOf(
            "input_review_unavailable_contact_title_unrecognized_or_ambiguous" to WechatOperationFailure.TITLE,
            "wechat_window_unavailable" to WechatOperationFailure.WINDOW,
            "input_point_outside_draft" to WechatOperationFailure.INPUT_AREA,
        )) {
            val guard = SecondaryOcrLoopGuard { 100L }
            assertTrue(guard.record("secondary_wechat_prepare_message", ToolResult("failed", """{"success":false,"status":"$status"}""", isError = true)))
            assertEquals(expected, guard.wechatOperationFailure)
        }
    }

    @Test fun correctingAnUnwrittenWechatMessageRequiresANewFullScreenshot() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val write = "secondary_wechat_write_message"
        fun failure(status: String) = ToolResult("write", """{"success":false,"status":"$status"}""", isError = true)
        guard.record("secondary_screenshot", fullScreenshot)
        assertFalse(guard.record(write, failure(WECHAT_INPUT_POSITION_REOBSERVE)))
        assertNotNull(guard.blockedResult(write, "premature"))
        assertNull(guard.blockedResult("secondary_screenshot", "observe"))
        guard.record("secondary_read_screen_text", success)
        val crop = fullScreenshot.copy(content = fullScreenshot.content.dropLast(1) + ""","crop_id":"crop"}""")
        guard.record("secondary_screenshot", crop)
        assertNotNull(guard.blockedResult(write, "crop-is-insufficient"))
        guard.record("secondary_screenshot", fullScreenshot)
        assertNull(guard.blockedResult(write, "corrected"))
        assertTrue(guard.record(write, failure(WECHAT_INPUT_POSITION_INVALID)))
        assertEquals(WechatOperationFailure.INPUT_AREA, guard.wechatOperationFailure)
        assertNotNull(guard.blockedResult(write, "second-failure-is-final"))
    }

    @Test fun missingFocusedFieldDoesNotPreventRecovery() {
        val guard = SecondaryOcrLoopGuard { 100L }
        for (reason in listOf("NO_EDITABLE_FOCUS", "PRE_INPUT_REJECTED")) {
            val missing = ToolResult("1", """{"success":false,"input_reason":"$reason","message":"No text was entered"}""")
            assertFalse(guard.record("secondary_input_text", missing))
        }
        assertFalse(guard.inputUncertain)
        assertNull(guard.blockedResult("secondary_input_text_at", "recover"))
        assertNull(guard.blockedResult("secondary_wechat_prepare_message", "recover-wechat"))
    }

    @Test fun observedInputMustBeReadBeforeActionAndNeverRepeatedInTurn() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val matched = ToolResult("input", """{"success":true,"action_submitted":true,"verification":"screen_match","field_verified":false}""")
        assertFalse(guard.record("secondary_input_text_at", matched))
        assertNotNull(guard.blockedResult("secondary_click", "send-before-observation"))
        assertNotNull(guard.blockedResult("secondary_wechat_send_prepared", "send-before-observation"))
        assertNotNull(guard.blockedResult("secondary_input_text_at", "duplicate"))
        assertNull(guard.blockedResult("secondary_read_screen_text", "observe"))
        guard.record("secondary_read_screen_text", fullOcr("visible", "partial"))
        assertNotNull(guard.blockedResult("secondary_click", "send-after-partial"))
        val crop = fullOcr("visible").copy(content = fullOcr("visible").content.replace("\"status\":\"complete\"", "\"status\":\"complete\",\"ocr_scope\":\"region\""))
        guard.record("secondary_read_screen_text", crop)
        assertNotNull(guard.blockedResult("secondary_click", "send-after-crop"))
        guard.record("secondary_read_screen_text", success)
        assertNull(guard.blockedResult("secondary_click", "action-after-observation"))
        assertNotNull(guard.blockedResult("phone_input_text", "duplicate-after-observation"))
        assertNotNull(guard.blockedResult("secondary_wechat_write_message", "duplicate-wechat"))
        assertNull(guard.blockedResult("secondary_wechat_adopt_draft", "adopt"))
    }

    @Test fun regionObservationDoesNotClearEarlierFullScreenFailure() {
        val guard = SecondaryOcrLoopGuard { 100L }
        guard.record("secondary_read_screen_text", windowFailure)
        val crop = fullOcr("visible").copy(content = fullOcr("visible").content.replace("\"status\":\"complete\"", "\"status\":\"complete\",\"ocr_scope\":\"region\""))
        guard.record("secondary_read_screen_text", crop)
        assertNotNull(guard.blockedResult("secondary_click", "still-blocked"))
        guard.record("secondary_read_screen_text", success)
        assertNull(guard.blockedResult("secondary_click", "recovered"))
    }

    @Test fun possiblySubmittedInputStopsEvenAfterReadAndAcrossToolAliases() {
        for (flag in listOf("action_submitted", "action_may_have_been_submitted")) {
            val guard = SecondaryOcrLoopGuard { 100L }
            val result = ToolResult("input", """{"success":false,"$flag":true,"verification":"unknown"}""", isError = true)
            assertTrue(guard.record("phone_input_text_at", result))
            guard.record("secondary_read_screen_text", success)
            assertTrue(guard.inputUncertain)
            assertNotNull(guard.blockedResult("secondary_input_text_at", "repeat"))
            assertNotNull(guard.blockedResult("secondary_click", "send"))
            assertNotNull(guard.blockedResult("secondary_wechat_adopt_draft", "adopt"))
        }
    }

    @Test fun stopsAfterThreeWindowFailuresEvenWithObservationsBetween() {
        val guard = SecondaryOcrLoopGuard { 100L }
        assertFalse(guard.record("secondary_read_screen_text", windowFailure))
        assertFalse(guard.record("secondary_wait", success))
        assertFalse(guard.record("secondary_read_screen_text", windowFailure))
        assertFalse(guard.record("secondary_screenshot", success))
        assertTrue(guard.record("secondary_read_screen_text", windowFailure))
    }

    @Test fun blocksActionsImmediatelyUntilSuccessfulRead() {
        val guard = SecondaryOcrLoopGuard { 100L }
        assertNull(guard.blockedResult("secondary_click", "0"))
        assertFalse(guard.record("secondary_read_screen_text", windowFailure))
        for (name in listOf("secondary_click", "phone_input_text_at", "secondary_handle_alert")) {
            assertNotNull(guard.blockedResult(name, "1"))
        }
        assertTrue(guard.shouldStopAfterBlockedAction())
        assertNull(guard.blockedResult("secondary_screenshot", "2"))
        assertNull(guard.blockedResult("secondary_wait", "3"))
        assertFalse(guard.record("secondary_read_screen_text", noFrame))
        assertNotNull(guard.blockedResult("secondary_click", "4"))
        assertFalse(guard.record("secondary_read_screen_text", success))
        assertFalse(guard.shouldStopAfterBlockedAction())
        assertNull(guard.blockedResult("secondary_click", "5"))
    }

    @Test fun unrelatedToolsAndIndependentBatchesAreNotBlocked() {
        val guard = SecondaryOcrLoopGuard { 100L }
        assertNotNull(guard.blockedResult("run_tool_batch", "batch-before"))
        val independent = JsonParser.parseString("""{"tool_calls":[{"name":"get_current_time","arguments":{}},{"name":"web_search","arguments":{"query":"test"}}]}""").asJsonObject
        assertNull(guard.blockedResult("run_tool_batch", "safe-before", independent))
        assertFalse(guard.shouldStopAfterBlockedAction())
        assertFalse(guard.record("secondary_read_screen_text", windowFailure))
        for (name in listOf("get_current_time", "search_web", "remember", "secondary_unrelated")) {
            assertNull(guard.blockedResult(name, "other"))
        }
        assertNotNull(guard.blockedResult("run_tool_batch", "batch-after"))
        assertNull(guard.blockedResult("run_tool_batch", "safe-after", independent))
        assertFalse(guard.shouldStopAfterBlockedAction())
        assertNotNull(guard.blockedResult("secondary_click", "action"))
    }

    @Test fun batchRejectsDisplayCallsNestingAndMalformedEntries() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val inputs = listOf(
            """{"tool_calls":[{"name":"secondary_click","arguments":{}}]}""",
            """{"tool_calls":[{"name":"phone_read_screen_text"}]}""",
            """{"tool_calls":[{"name":"run_tool_batch","arguments":{}}]}""",
            """{"tool_calls":[{"name":"secondary_future_tool"}]}""",
            """{"tool_calls":[]}""", """{"tool_calls":[null]}""",
            """{"tool_calls":[{"name":12}]}""",
            """{"tool_calls":[{"name":"get_current_time","arguments":[]}]}"""
        )
        inputs.forEach { json ->
            assertNotNull(guard.blockedResult("run_tool_batch", "batch", JsonParser.parseString(json).asJsonObject))
        }
    }

    @Test fun partialOrMalformedOcrDoesNotUnlockActions() {
        val guard = SecondaryOcrLoopGuard { 100L }
        assertFalse(guard.record("secondary_read_screen_text", windowFailure))
        for (result in listOf(
            fullOcr("visible", "partial"),
            ToolResult("1", """{"success":true,"method":"local_ocr"}"""),
            ToolResult("1", """{"success":true,"method":"local_ocr","status":"complete","width":1080,"height":2400,"ui_tree":"tree","lines":[null]}""")
        )) {
            assertFalse(guard.record("secondary_read_screen_text", result))
            assertNotNull(guard.blockedResult("secondary_click", "blocked"))
        }
        assertFalse(guard.record("secondary_read_screen_text", fullOcr("visible")))
        assertNull(guard.blockedResult("secondary_click", "allowed"))
    }

    @Test fun partialOcrReportsInformationalTextAndExplainsBlockedActions() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val partial = fullOcr("visible", "partial")
        assertFalse(guard.record("secondary_read_screen_text", partial))
        assertEquals(SecondaryOcrOutcome.PARTIAL, guard.lastObservationOutcome())
        val reported = guard.withObservationHint(partial)
        val json = JsonParser.parseString(reported.content).asJsonObject
        assertTrue(reported.isError)
        assertFalse(json.get("success").asBoolean)
        assertFalse(json.get("actionable").asBoolean)
        assertEquals("PARTIAL", json.get("observation_failure_reason").asString)
        assertEquals("visible", json.getAsJsonArray("lines")[0].asJsonObject.get("text").asString)
        assertTrue(json.get("warning").asString.contains("must not be used for coordinate actions"))
        assertTrue(requireNotNull(guard.blockedResult("secondary_click", "click")).content.contains("PARTIAL"))
        val unrelated = ToolResult("other", "{\"success\":true}")
        guard.record("get_current_time", unrelated)
        assertEquals(unrelated, guard.withObservationHint(unrelated))
        guard.record("secondary_read_screen_text", success)
        assertEquals(SecondaryOcrOutcome.COMPLETE, guard.lastObservationOutcome())
        assertNull(guard.blockedResult("secondary_click", "after"))
    }

    @Test fun frameAndWindowFailuresUseFixedDiagnosticCategories() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val changed = ToolResult("1", """{"success":false,"message":"Screen changed during text recognition; observe again"}""")
        guard.record("secondary_read_screen_text", changed)
        assertEquals(SecondaryOcrOutcome.SCREEN_CHANGED, guard.lastObservationOutcome())
        assertTrue(requireNotNull(guard.blockedResult("secondary_click", "click")).content.contains("SCREEN_CHANGED"))
        guard.record("secondary_read_screen_text", windowFailure)
        assertEquals(SecondaryOcrOutcome.WINDOW_UNAVAILABLE, guard.lastObservationOutcome())
        guard.record("secondary_read_screen_text", noFrame)
        assertEquals(SecondaryOcrOutcome.FRAME_UNAVAILABLE, guard.lastObservationOutcome())
    }

    @Test fun changingScreenBlocksClickUntilFreshReadAndStopsIfChangePersists() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val changed = ToolResult("read", """{"success":false,"message":"Screen changed during text recognition; observe again"}""")
        assertFalse(guard.record("secondary_read_screen_text", changed))
        val blocked = requireNotNull(guard.blockedResult("secondary_click", "click"))
        assertTrue(blocked.content.contains("Never reuse old coordinates"))
        assertNull(guard.blockedResult("secondary_read_screen_text", "reread"))
        assertFalse(guard.record("secondary_read_screen_text", fullOcr("target")))
        assertNull(guard.blockedResult("secondary_click", "new-click"))
        repeat(2) { assertFalse(guard.record("secondary_read_screen_text", changed)) }
        assertTrue(guard.record("secondary_read_screen_text", changed))
        assertEquals(SecondaryOcrOutcome.SCREEN_CHANGED, guard.lastObservationOutcome())
    }

    @Test fun changingScreenAllowsOnlyOneClickWithTheFreshCrop() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val changed = ToolResult("read", """{"success":false,"message":"Screen changed during text recognition; observe again"}""")
        val crop = ToolResult("crop", """{"success":true,"coordinate_space":"image_pixels","crop_id":"fresh"}""")
        val arguments = JsonObject().apply { addProperty("crop_id", "fresh") }
        guard.record("secondary_read_screen_text", changed)
        assertNotNull(guard.blockedResult("secondary_click", "unobserved", arguments))
        guard.record("secondary_screenshot", crop)
        assertNotNull(guard.blockedResult("secondary_click", "missing-id"))
        assertNotNull(guard.blockedResult("secondary_input_text_at", "wrong-action", arguments))
        assertNull(guard.blockedResult("secondary_click", "observed", arguments))
        assertNotNull(guard.blockedResult("secondary_click", "repeated", arguments))
    }

    @Test fun wechatCanRecoverOneClickAfterPostActionOcrTimeout() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val timeout = ToolResult("ocr", """{"success":false,"message":"Post-action OCR timed out"}""")
        val wechat = JsonObject().apply { addProperty("package_name", "com.tencent.mm") }
        guard.record("secondary_open_app", actionWithObservation(timeout), wechat)
        assertEquals(SecondaryOcrOutcome.OCR_TIMEOUT, guard.lastObservationOutcome())
        guard.record("secondary_screenshot", fullScreenshot)
        val crop = ToolResult("crop", """{"success":true,"coordinate_space":"image_pixels","crop_id":"fresh"}""")
        val arguments = JsonObject().apply { addProperty("crop_id", "fresh") }
        assertNotNull(guard.blockedResult("secondary_click", "before-crop", arguments))
        guard.record("secondary_screenshot", crop)
        assertNull(guard.blockedResult("secondary_click", "after-crop", arguments))
        assertNotNull(guard.blockedResult("secondary_click", "stale-crop", arguments))
        assertNotNull(guard.blockedResult("secondary_input_text_at", "still-blocked", arguments))
        guard.record("secondary_read_screen_text", windowFailure)
        guard.record("secondary_screenshot", crop)
        assertNotNull(guard.blockedResult("secondary_click", "window-unavailable", arguments))
    }

    @Test fun oldFailuresAndTransientFramesDoNotStopButDoNotUnlockActions() {
        var now = 0L
        val guard = SecondaryOcrLoopGuard { now }
        repeat(10) { assertFalse(guard.record("secondary_read_screen_text", noFrame)) }
        repeat(2) { assertFalse(guard.record("secondary_read_screen_text", windowFailure)) }
        now = 30_001L
        repeat(2) { assertFalse(guard.record("secondary_read_screen_text", windowFailure)) }
        assertNotNull(guard.blockedResult("secondary_click", "1"))
        assertTrue(guard.record("secondary_read_screen_text", windowFailure))
    }

    @Test fun failedObservationBlocksActionsEvenWithoutPreviousWindowFailure() {
        val guard = SecondaryOcrLoopGuard { 100L }
        assertFalse(guard.record("secondary_read_screen_text", noFrame))
        for (name in listOf("secondary_click", "secondary_input_text_at", "phone_click_image")) {
            assertNotNull(guard.blockedResult(name, "action"))
        }
        assertNull(guard.blockedResult("secondary_wait", "wait"))
        assertNull(guard.blockedResult("secondary_screenshot", "screenshot"))
        assertNull(guard.blockedResult("get_current_time", "unrelated"))
        assertFalse(guard.record("secondary_read_screen_text", success))
        assertNull(guard.blockedResult("secondary_click", "recovered"))
    }

    @Test fun differentObservationFailuresBreakConsecutiveWindowFailureCount() {
        val guard = SecondaryOcrLoopGuard { 100L }
        repeat(3) {
            assertFalse(guard.record("secondary_read_screen_text", windowFailure))
            assertFalse(guard.record("secondary_read_screen_text", noFrame))
        }
        assertFalse(guard.record("secondary_read_screen_text", windowFailure))
        assertFalse(guard.record("secondary_read_screen_text", windowFailure))
        assertTrue(guard.record("secondary_read_screen_text", windowFailure))
    }

    @Test fun emptyWindowCanStillLaunchAfterOtherObservationFailure() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val empty = ToolResult("1", """{"success":false,"message":"Cannot safely inspect all secondary display windows","reason":"no_windows"}""")
        assertFalse(guard.record("secondary_read_screen_text", noFrame))
        assertNull(guard.blockedResult("secondary_open_app", "allowed"))
        assertFalse(guard.record("secondary_read_screen_text", empty))
        assertNotNull(guard.blockedResult("secondary_open_app", "blocked"))
    }

    @Test fun unreadableOrStaleScreenAllowsOnlyOneLaunchBeforeSuccessfulObservation() {
        val messages = listOf(
            "No fresh secondary display frame; observe again",
            "Secondary display frame is stale; observe again",
            "No readable text; screen may be blank or protected"
        )
        messages.forEach { message ->
            val guard = SecondaryOcrLoopGuard { 100L }
            val failed = ToolResult("1", com.google.gson.JsonObject().apply {
                addProperty("success", false)
                addProperty("message", message)
            }.toString())
            assertFalse(guard.record("secondary_read_screen_text", failed))
            assertNotNull(guard.blockedResult("secondary_click", "click"))
            assertNull(guard.blockedResult("secondary_open_app", "first"))
            assertFalse(guard.record("secondary_open_app", ToolResult("first", "failed", isError = true)))
            assertFalse(guard.record("secondary_read_screen_text", failed))
            assertNotNull(guard.blockedResult("secondary_open_app", "second"))
            assertFalse(guard.record("secondary_read_screen_text", success))
            assertNull(guard.blockedResult("secondary_click", "recovered"))
            assertFalse(guard.record("secondary_read_screen_text", failed))
            assertNull(guard.blockedResult("secondary_open_app", "new-epoch"))
        }
    }

    @Test fun emptyDisplayAllowsOneAppLaunchButNotBlindInput() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val empty = ToolResult("1", """{"success":false,"message":"Cannot safely inspect all secondary display windows","reason":"no_windows"}""")
        assertFalse(guard.record("secondary_read_screen_text", empty))
        for (name in listOf("secondary_list_apps", "phone_list_apps", "secondary_wait_for_element", "phone_wait_for_element")) {
            assertNull(guard.blockedResult(name, "query"))
        }
        assertNotNull(guard.blockedResult("secondary_click", "2"))
        assertNull(guard.blockedResult("secondary_open_app", "3"))
        assertNotNull(guard.blockedResult("secondary_open_app", "4"))
        assertNotNull(guard.blockedResult("secondary_input_text", "5"))
        assertTrue(guard.shouldStopAfterBlockedAction())
        assertFalse(guard.record("secondary_read_screen_text", success))
        assertNull(guard.blockedResult("secondary_click", "6"))
    }

    @Test fun successfulLaunchAllowsBoundedWindowStartupWithoutRepeatedLaunch() {
        var now = 0L
        val guard = SecondaryOcrLoopGuard { now }
        val empty = ToolResult("1", """{"success":false,"message":"Cannot safely inspect all secondary display windows","reason":"no_windows"}""")
        val opened = ToolResult("2", """{"success":true,"message":"Opened app"}""")
        assertFalse(guard.record("secondary_read_screen_text", empty))
        assertNull(guard.blockedResult("secondary_open_app", "2"))
        assertFalse(guard.record("secondary_open_app", opened))
        repeat(5) {
            now += 1_000
            assertFalse(guard.record("secondary_read_screen_text", empty))
            assertNotNull(guard.blockedResult("secondary_open_app", "retry"))
            assertFalse(guard.shouldStopAfterBlockedAction())
        }
        assertFalse(guard.record("secondary_read_screen_text", success))
        assertNull(guard.blockedResult("secondary_click", "ready"))
    }

    @Test fun successfulLaunchWithNoWindowEventuallyStops() {
        var now = 0L
        val guard = SecondaryOcrLoopGuard { now }
        val empty = ToolResult("1", """{"success":false,"message":"Cannot safely inspect all secondary display windows","reason":"no_windows"}""")
        assertFalse(guard.record("secondary_read_screen_text", empty))
        assertNull(guard.blockedResult("secondary_open_app", "2"))
        assertFalse(guard.record("secondary_open_app", ToolResult("2", """{"success":true}""")))
        now = 15_000
        assertFalse(guard.record("secondary_read_screen_text", empty))
        assertFalse(guard.record("secondary_read_screen_text", empty))
        assertTrue(guard.record("secondary_read_screen_text", empty))
    }

    @Test fun failedLaunchDoesNotSuppressWindowFailures() {
        val guard = SecondaryOcrLoopGuard { 0L }
        val empty = ToolResult("1", """{"success":false,"message":"Cannot safely inspect all secondary display windows","reason":"no_windows"}""")
        assertFalse(guard.record("secondary_read_screen_text", empty))
        assertNull(guard.blockedResult("secondary_open_app", "2"))
        assertFalse(guard.record("secondary_open_app", ToolResult("2", "failed", isError = true)))
        assertFalse(guard.record("secondary_read_screen_text", empty))
        assertTrue(guard.record("secondary_read_screen_text", empty))
    }

    @Test fun unchangedReadsKeepWarningWithoutStoppingPolling() {
        val guard = SecondaryOcrLoopGuard { 100L }
        repeat(3) {
            assertFalse(guard.record("secondary_read_screen_text", fullOcr("same")))
            assertEquals(fullOcr("same"), guard.withObservationHint(fullOcr("same")))
            assertFalse(guard.record("secondary_wait", success))
            assertFalse(guard.record("secondary_screenshot", success))
        }
        val result = fullOcr("same")
        assertFalse(guard.record("secondary_read_screen_text", result))
        val payload = JsonParser.parseString(guard.withObservationHint(result).content).asJsonObject
        assertEquals("same", payload.getAsJsonArray("lines")[0].asJsonObject.get("text").asString)
        assertTrue(payload.has("repeated_observation_hint"))
        repeat(10) {
            assertFalse(guard.record("secondary_wait", success))
            assertFalse(guard.record("secondary_read_screen_text", result))
            assertTrue(JsonParser.parseString(guard.withObservationHint(result).content).asJsonObject.has("repeated_observation_hint"))
        }
        assertFalse(guard.record("secondary_read_screen_text", fullOcr("arrived")))
        assertNull(guard.blockedResult("secondary_click", "next"))
    }

    @Test fun repeatedReadsIgnoreTreeChangesOrderAndSmallCoordinateJitter() {
        val guard = SecondaryOcrLoopGuard { 100L }
        fun result(tree: String, firstX: Int, secondX: Int, reverse: Boolean): ToolResult {
            val lines = listOf(
                """{"text":"contact","bounds":[$firstX,100,${firstX + 100},140]}""",
                """{"text":"message","bounds":[$secondX,400,${secondX + 120},440]}"""
            ).let { if (reverse) it.reversed() else it }
            return ToolResult("1", """{"success":true,"method":"local_ocr","status":"complete","width":1000,"height":2000,"ui_tree":"$tree","lines":[${lines.joinToString()}]}""")
        }
        repeat(3) { assertFalse(guard.record("secondary_read_screen_text", result("tree-$it", 100 + it, 200 + it, it % 2 == 0))) }
        val jittered = result("another-tree", 103, 203, true)
        assertFalse(guard.record("secondary_read_screen_text", jittered))
        assertTrue(JsonParser.parseString(guard.withObservationHint(jittered).content).asJsonObject.has("repeated_observation_hint"))
        val moved = result("another-tree", 300, 203, true)
        assertFalse(guard.record("secondary_read_screen_text", moved))
        assertFalse(JsonParser.parseString(guard.withObservationHint(moved).content).asJsonObject.has("repeated_observation_hint"))
    }

    @Test fun invalidOcrCoordinatesCannotTriggerRepeatedReadHint() {
        val guard = SecondaryOcrLoopGuard { 100L }
        val invalid = ToolResult("1", """{"success":true,"method":"local_ocr","status":"complete","width":1080,"height":2400,"ui_tree":"tree","lines":[{"text":"visible","bounds":[0,0,1200,30]}]}""")
        repeat(5) { assertFalse(guard.record("secondary_read_screen_text", invalid)) }
        assertFalse(JsonParser.parseString(guard.withObservationHint(invalid).content).asJsonObject.has("repeated_observation_hint"))
    }

    @Test fun actionChangedPagePartialAndElapsedTimeResetRepeatedReads() {
        var now = 0L
        val guard = SecondaryOcrLoopGuard { now }
        repeat(3) { assertFalse(guard.record("secondary_read_screen_text", fullOcr("a"))) }
        assertFalse(guard.record("secondary_click", success))
        repeat(3) { assertFalse(guard.record("secondary_read_screen_text", fullOcr("a"))) }
        repeat(3) { assertFalse(guard.record("secondary_read_screen_text", fullOcr("b"))) }
        assertFalse(guard.record("secondary_read_screen_text", fullOcr("b", "partial")))
        repeat(3) { assertFalse(guard.record("secondary_read_screen_text", fullOcr("b"))) }
        now = 30_001L
        repeat(3) { assertFalse(guard.record("secondary_read_screen_text", fullOcr("b"))) }
        assertFalse(guard.record("secondary_read_screen_text", fullOcr("b")))
        assertTrue(JsonParser.parseString(guard.withObservationHint(fullOcr("b")).content).asJsonObject.has("repeated_observation_hint"))
    }

    @Test fun rejectedActionDoesNotResetRepeatedReads() {
        val guard = SecondaryOcrLoopGuard { 100L }
        repeat(3) { assertFalse(guard.record("secondary_read_screen_text", fullOcr("a"))) }
        assertFalse(guard.record("secondary_click", ToolResult("1", """{"success":false}""")))
        assertFalse(guard.record("secondary_read_screen_text", fullOcr("a")))
        assertTrue(JsonParser.parseString(guard.withObservationHint(fullOcr("a")).content).asJsonObject.has("repeated_observation_hint"))
    }
}
