package com.alipay.pi.ui.settings

import com.alipay.pi.wechat.WechatReplyCandidate
import com.alipay.pi.wechat.WechatReplyRule
import org.junit.Assert.assertEquals
import org.junit.Test

class WechatReplySettingsTest {
    @Test fun alreadyBoundConversationsAreExcludedRegardlessOfAgent() {
        val bound = WechatReplyCandidate("one", "person-one", "First")
        val available = WechatReplyCandidate("two", "person-two", "Second")
        val rules = listOf(WechatReplyRule(shortcutId = "one", personKey = "person-one",
            displayName = "First", agentId = "another-agent"))

        assertEquals(listOf(available), unboundWechatCandidates(listOf(bound, available), rules))
    }
}
