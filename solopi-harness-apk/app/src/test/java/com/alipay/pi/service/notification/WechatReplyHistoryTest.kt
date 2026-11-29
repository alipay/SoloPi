package com.alipay.pi.service.notification

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WechatReplyHistoryTest {
    @Test fun messagesFromDifferentAppsHaveIndependentClaims() {
        val wechat = WechatReplyHistory.claim("", 1_000, "chat", "sender", 900, "fingerprint")!!
        val ding = WechatReplyHistory.claim(wechat, 1_001, "chat", "sender", 900, "fingerprint", "com.example.ding")!!
        assertNull(WechatReplyHistory.claim(ding, 1_002, "chat", "sender", 900, "fingerprint", "com.example.ding"))
    }

    @Test fun sameMessageCannotBeClaimedTwiceEvenAfterNotificationReposts() {
        val first = WechatReplyHistory.claim("", 1_000, "conversation", "sender", 900, "fingerprint")!!
        assertNull(WechatReplyHistory.claim(first, 1_100, "conversation", "sender", 900, "fingerprint"))
        assertNotNull(WechatReplyHistory.claim(first, 1_100, "conversation", "sender", 901, "fingerprint"))
    }

    @Test fun expiredEntriesAreDroppedButClockRollbackKeepsClaims() {
        val first = WechatReplyHistory.claim("", 10_000, "conversation", "sender", 900, "fingerprint")!!
        assertNull(WechatReplyHistory.claim(first, 9_000, "conversation", "sender", 900, "fingerprint"))
        assertNotNull(WechatReplyHistory.claim(first, 131_000, "conversation", "sender", 900, "fingerprint"))
    }

    @Test fun fullHistoryFailsClosed() {
        var state = ""
        repeat(512) { state = WechatReplyHistory.claim(state, 1_000, "conversation", "sender", it.toLong(), "fingerprint")!! }
        assertNull(WechatReplyHistory.claim(state, 1_001, "conversation", "sender", 999, "fingerprint"))
    }

    @Test fun lengthPrefixedIdentityFieldsDoNotCollide() {
        val first = WechatReplyHistory.claim("", 1_000, "a\u0000b", "c", 1, "f")!!
        assertNotNull(WechatReplyHistory.claim(first, 1_001, "a", "b\u0000c", 1, "f"))
    }

    @Test fun disconnectOrNotificationRevisionInvalidatesPendingRequest() {
        assertTrue(WechatReplyHistory.isCurrent(true, 2, 2, 9, 9))
        assertFalse(WechatReplyHistory.isCurrent(false, 2, 2, 9, 9))
        assertFalse(WechatReplyHistory.isCurrent(true, 3, 2, 9, 9))
        assertFalse(WechatReplyHistory.isCurrent(true, 2, 2, 10, 9))
        assertFalse(WechatReplyHistory.isCurrent(true, 2, 2, null, 9))
    }
}
