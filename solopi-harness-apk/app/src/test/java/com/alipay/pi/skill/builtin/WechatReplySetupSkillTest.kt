package com.alipay.pi.skill.builtin

import com.alipay.pi.wechat.WechatReplyCandidate
import com.alipay.pi.wechat.WechatReplyRule
import com.alipay.pi.wechat.WechatNotificationCompatibility
import com.alipay.pi.wechat.SECONDARY_DISPLAY_ROUTE
import com.alipay.pi.wechat.SecondaryRuleConflictException
import com.alipay.pi.wechat.SecondaryRuleAmbiguousException
import com.alipay.pi.wechat.SecondaryWechatDiagnosticState
import com.alipay.pi.service.notification.SecondaryWechatNotificationDiagnostic
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.skill.ToolCall
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WechatReplySetupSkillTest {
    @Test fun promptsOnlyWhenNotificationAccessWasNotGranted() = runBlocking {
        fun listenerSkill(granted: Boolean) = WechatReplySetupSkill(
            { false }, { emptyList() }, { WechatNotificationCompatibility.NO_NOTIFICATION },
            { emptyList() }, { true }, { }, { _, _, _ -> error("unexpected") },
            listenerAccessGranted = { granted },
        )
        val call = ToolCall("permission", "list_wechat_reply_candidates", JsonObject())
        val disconnected = listenerSkill(true).execute(call)
        val denied = listenerSkill(false).execute(call)
        assertNull(disconnected.requiredPermission)
        assertEquals(CapabilityPermission.NOTIFICATION_ACCESS, denied.requiredPermission)
        val data = JsonParser.parseString(denied.content).asJsonObject
        assertEquals("LISTENER_DISCONNECTED", data["code"].asString)
        assertEquals("notification_access", data["required_permission"].asString)
        assertFalse(data["retryable"].asBoolean)
    }

    @Test fun secondaryDiagnosticSummaryExposesOnlyFixedFields() {
        assertEquals("NOT_OBSERVED", secondaryDiagnosticSummary(SecondaryWechatDiagnosticState.NotObserved).get("state").asString)
        assertEquals("UNAVAILABLE", secondaryDiagnosticSummary(SecondaryWechatDiagnosticState.Unavailable).get("state").asString)
        val diagnostic = SecondaryWechatNotificationDiagnostic(
            true, true, false, true, false, true, false, false, false, false, false,
            SecondaryWechatNotificationDiagnostic.TextForm.SINGLE_LINE,
            SecondaryWechatNotificationDiagnostic.BigTextForm.MISSING,
            SecondaryWechatNotificationDiagnostic.TemplateForm.DEFAULT, true, false,
        )
        val json = secondaryDiagnosticSummary(SecondaryWechatDiagnosticState.Observed(diagnostic))
        assertEquals(setOf("state", "current_user", "content_intent_present", "intent_creator_wechat",
            "intent_creator_current_user", "intent_activity", "grouped", "message_array", "history",
            "historic_messages_form", "remote_input_history_form", "text_lines", "summary", "multiple_count",
            "notification_number_form", "text_form", "big_text_form", "template_form",
            "recent_at_observation", "preliminary_eligible_at_observation"), json.keySet())
        assertFalse(json.get("preliminary_eligible_at_observation").asBoolean)
        assertTrue(json.get("grouped").asBoolean)
    }
    private fun arguments(name: String = "余亮（太玄）", agent: String = "agent") = JsonObject().apply {
        addProperty("conversation_name", name)
        addProperty("agent_id", agent)
    }

    private fun skill(stored: MutableList<WechatReplyRule>, agentExists: Boolean = true,
                      create: suspend (String, String, String?) -> WechatReplyRule = { name, agent, reply ->
                          WechatReplyRule(shortcutId = "", personKey = "", displayName = name, agentId = agent,
                              route = SECONDARY_DISPLAY_ROUTE, requestedReply = reply).also(stored::add)
                      }) = WechatReplySetupSkill(
        { false }, { emptyList() }, { WechatNotificationCompatibility.NO_NOTIFICATION },
        { stored.toList() }, { agentExists }, { stored.add(it); Unit }, create
    )

    @Test fun secondaryToolCreatesOnlyPendingDisabledDraftAndReadsSavedResult() = runBlocking {
        val stored = mutableListOf<WechatReplyRule>()
        val args = arguments().apply { addProperty("reply_instruction", "  稍后回复  ") }
        val result = skill(stored).execute(ToolCall("call", "prepare_secondary_wechat_reply_rule", args))
        assertFalse(result.isError)
        assertEquals("稍后回复", stored.single().requestedReply)
        val rule = JsonParser.parseString(result.content).asJsonObject.getAsJsonObject("rule")
        assertEquals(stored.single().id, rule.get("id").asString)
        assertEquals("pending", rule.get("binding_state").asString)
        assertEquals("secondary_display", rule.get("route").asString)
        assertFalse(rule.get("enabled").asBoolean)
        assertFalse(rule.has("secondaryWechatId"))
        assertFalse(result.content.contains("稍后回复"))
    }

    @Test fun secondaryToolRejectsInvalidInputAndMissingAgentWithoutWriting() = runBlocking {
        val stored = mutableListOf<WechatReplyRule>()
        val unknown = skill(stored, agentExists = false).execute(ToolCall("1", "prepare_secondary_wechat_reply_rule", arguments()))
        assertTrue(unknown.isError)
        assertEquals("AGENT_NOT_FOUND", JsonParser.parseString(unknown.content).asJsonObject.get("code").asString)
        val invalid = skill(stored).execute(ToolCall("2", "prepare_secondary_wechat_reply_rule", arguments(name = " ")))
        assertTrue(invalid.isError)
        assertEquals("INVALID_ARGUMENT", JsonParser.parseString(invalid.content).asJsonObject.get("code").asString)
        assertTrue(stored.isEmpty())
    }

    @Test fun secondaryToolDoesNotReportSuccessWhenReadbackIsMissing() = runBlocking {
        val stored = mutableListOf<WechatReplyRule>()
        val skill = skill(stored, create = { name, agent, reply ->
            WechatReplyRule(shortcutId = "", personKey = "", displayName = name, agentId = agent,
                route = SECONDARY_DISPLAY_ROUTE, requestedReply = reply)
        })
        val result = skill.execute(ToolCall("1", "prepare_secondary_wechat_reply_rule", arguments()))
        assertTrue(result.isError)
        assertEquals("SETUP_FAILED", JsonParser.parseString(result.content).asJsonObject.get("code").asString)
    }

    @Test fun secondaryToolExplainsSameNameConflicts() = runBlocking {
        for ((error, code) in listOf(SecondaryRuleConflictException() to "RULE_EXISTS", SecondaryRuleAmbiguousException() to "AMBIGUOUS_CONVERSATION")) {
            val skill = skill(mutableListOf(), create = { _, _, _ -> throw error })
            val result = skill.execute(ToolCall("1", "prepare_secondary_wechat_reply_rule", arguments()))
            assertTrue(result.isError)
            assertEquals(code, JsonParser.parseString(result.content).asJsonObject.get("code").asString)
        }
    }

    @Test fun bindingToolRequiresRuleIdAndDoesNotAcceptIdentityOrConfirm() = runBlocking {
        var started: String? = null
        val skill = WechatReplySetupSkill({ false }, { emptyList() }, { WechatNotificationCompatibility.NO_NOTIFICATION },
            { emptyList() }, { true }, { }, { _, _, _ -> error("unexpected") },
            { ruleId -> started = ruleId; com.alipay.pi.wechat.SecondaryWechatBindingState.Unavailable(ruleId) })
        val missing = skill.execute(ToolCall("1", "request_secondary_wechat_binding", JsonObject()))
        assertTrue(missing.isError)
        val schema = skill.getToolDefinitions().single { it.name == "request_secondary_wechat_binding" }.parameters
        assertEquals(setOf("rule_id"), schema.getAsJsonObject("properties").keySet())
        val args = JsonObject().apply { addProperty("rule_id", "rule") }
        val result = skill.execute(ToolCall("2", "request_secondary_wechat_binding", args))
        assertEquals("rule", started)
        assertEquals("UNAVAILABLE", JsonParser.parseString(result.content).asJsonObject.get("state").asString)
    }

    @Test fun exactNameMustMatchOneObservedIdentity() {
        val person = WechatReplyCandidate("conversation-a", "person-a", "余亮（太玄）")
        val other = WechatReplyCandidate("conversation-b", "person-b", "余亮")
        assertEquals(CandidateSelection.Found(person), chooseCandidate(listOf(person, other), "余亮（太玄）"))
        assertEquals(CandidateSelection.Missing, chooseCandidate(listOf(person), "余亮"))
        assertEquals(CandidateSelection.Missing, chooseCandidate(emptyList(), "余亮（太玄）"))
        assertEquals(CandidateSelection.Ambiguous, chooseCandidate(listOf(person, person.copy(shortcutId = "other")), "余亮（太玄）"))
    }

    @Test fun existingRuleIsNeverOverwrittenOrDisabled() {
        val candidate = WechatReplyCandidate("conversation", "person", "Name")
        val enabled = WechatReplyRule(id = "rule", shortcutId = "conversation", personKey = "person",
            displayName = "Name", agentId = "agent", enabled = true, enabledAt = 10)
        assertEquals(ExistingRuleDecision.Unchanged(enabled), existingRuleDecision(listOf(enabled), candidate, "agent"))
        assertEquals(ExistingRuleDecision.Conflict, existingRuleDecision(listOf(enabled), candidate, "other"))
        assertEquals(ExistingRuleDecision.Create, existingRuleDecision(emptyList(), candidate, "agent"))
    }

    @Test fun compatibilitySummaryContainsOnlyFixedDiagnosticFields() {
        WechatNotificationCompatibility.entries.forEach { state ->
            val summary = compatibilitySummary(state)
            assertEquals(setOf("state", "description"), summary.keySet())
            assertEquals(state.name, summary.get("state").asString)
        }
    }
}
