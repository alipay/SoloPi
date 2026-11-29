package com.alipay.pi.ui.settings

import com.alipay.pi.data.model.AgentConfig
import com.alipay.pi.wechat.WechatReplyRule
import com.alipay.pi.wechat.updateReplyRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AgentOrphanRulesTest {
    @Test fun onlyRulesWithoutAnExistingAgentAreOrphans() {
        val agent = AgentConfig(id = "agent-1", name = "A")
        val bound = WechatReplyRule(id = "r1", shortcutId = "s1", personKey = "p1", displayName = "One", agentId = agent.id)
        val orphan = WechatReplyRule(id = "r2", shortcutId = "s2", personKey = "p2", displayName = "Two", agentId = "deleted")
        assertEquals(listOf(orphan), findOrphanRules(listOf(agent), listOf(bound, orphan)))
    }

    @Test fun reassignmentDisablesAnEnabledRule() {
        val old = WechatReplyRule(shortcutId = "s", personKey = "p", displayName = "One", agentId = "deleted", enabled = true, enabledAt = 10)
        val reassigned = updateReplyRule(old, old.copy(agentId = "current"))
        assertFalse(reassigned.enabled)
        assertEquals(0L, reassigned.enabledAt)
        assertEquals("current", reassigned.agentId)
    }
}
