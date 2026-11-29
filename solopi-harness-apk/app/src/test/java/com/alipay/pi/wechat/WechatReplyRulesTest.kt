package com.alipay.pi.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.google.gson.Gson

class WechatReplyRulesTest {
    private val rule = WechatReplyRule(id = "id", shortcutId = "chat", personKey = "person",
        displayName = "Contact", agentId = "agent")

    @Test fun newRulesAreAlwaysDisabled() {
        val added = updateReplyRule(null, rule.copy(enabled = true, enabledAt = 100))
        assertFalse(added.enabled)
        assertEquals(0L, added.enabledAt)
    }

    @Test fun enableTimeStartsAtFirstEnableAndResetsOnDisable() {
        val enabled = enableReplyRule(rule, true, 100)
        assertTrue(enabled.enabled)
        assertEquals(100L, enabled.enabledAt)
        assertEquals(enabled, enableReplyRule(enabled, true, 200))
        val disabled = enableReplyRule(enabled, false, 300)
        assertFalse(disabled.enabled)
        assertEquals(0L, disabled.enabledAt)
        assertEquals(400L, enableReplyRule(disabled, true, 400).enabledAt)
    }

    @Test fun updatingAgentDisablesAndCannotChangeBoundIdentity() {
        val enabled = enableReplyRule(rule, true, 100)
        val updated = updateReplyRule(enabled, enabled.copy(agentId = "new-agent"))
        assertFalse(updated.enabled)
        assertEquals(0L, updated.enabledAt)
        assertThrows(IllegalArgumentException::class.java) {
            updateReplyRule(enabled, enabled.copy(personKey = "other"))
        }
    }

    @Test fun editingStaleRuleCannotReenable() {
        val stored = enableReplyRule(rule, false, 100)
        val stale = rule.copy(enabled = true, enabledAt = 50, displayName = "New name")
        val result = updateReplyRule(stored, stale)
        assertFalse(result.enabled)
        assertEquals(0L, result.enabledAt)
        assertEquals("New name", result.displayName)
    }

    @Test fun legacyJsonRemainsNotificationRule() {
        val old = Gson().fromJson("""{"id":"old","shortcutId":"chat","personKey":"person","displayName":"Contact","agentId":"agent","enabled":true,"enabledAt":100}""", WechatReplyRule::class.java)
        assertFalse(old.isSecondary)
        assertTrue(old.isBound)
        assertTrue(old.enabled)
    }

    @Test fun packageIdentityAndArchiveConsentAreIndependentOfLegacyReply() {
        assertTrue(rule.matchesConversation("com.tencent.mm", "chat", "person"))
        assertFalse(rule.matchesConversation("com.example.chat", "chat", "person"))
        val legacy = rule.copy(enabled = true, enabledAt = 150)
        val recording = configureMessagingRule(legacy, MessagingMode.REPLY, null, 200)
        assertEquals(150L, recording.enabledAt)
        assertEquals(200L, recording.archiveSince)
        val changed = configureMessagingRule(recording, MessagingMode.REPLY, "Short reply", 250)
        assertEquals(250L, changed.enabledAt)
        assertEquals(200L, changed.archiveSince)
        val archived = configureMessagingRule(changed, MessagingMode.ARCHIVE, "Short reply", 300)
        assertFalse(archived.enabled)
        assertEquals(200L, archived.archiveSince)
        assertEquals(0L, configureMessagingRule(archived, MessagingMode.PAUSED, null, 350).archiveSince)
        assertEquals(0L, updateReplyRule(recording, recording.copy(agentId = "new-agent")).archiveSince)
    }

    @Test fun secondaryDraftCannotBeEnabledBeforeBinding() {
        val draft = WechatReplyRule(shortcutId = "", personKey = "", displayName = "Contact", agentId = "agent",
            route = SECONDARY_DISPLAY_ROUTE)
        assertFalse(draft.isBound)
        assertFalse(enableReplyRule(draft, true, 100).enabled)
        val verified = draft.copy(secondaryWechatId = "wxid_verified")
        assertTrue(verified.isBound)
        assertFalse(enableReplyRule(verified, true, 100).enabled)
        val consented = enableReplyRule(verified.copy(secondaryConsentGranted = true), true, 100)
        assertTrue(consented.enabled)
        assertEquals(100L, consented.enabledAt)
        assertFalse(enableReplyRule(consented, false, 200).secondaryConsentGranted)
    }

    @Test fun genericUpdateCannotChangeVerifiedIdentityOrInstruction() {
        val bound = WechatReplyRule(shortcutId = "", personKey = "", displayName = "Contact", agentId = "agent",
            route = SECONDARY_DISPLAY_ROUTE, secondaryWechatId = "wxid_a", requestedReply = "Later")
        assertThrows(IllegalArgumentException::class.java) { updateReplyRule(bound, bound.copy(secondaryWechatId = "wxid_b")) }
        assertThrows(IllegalArgumentException::class.java) { updateReplyRule(bound, bound.copy(requestedReply = "Other")) }
    }
}
