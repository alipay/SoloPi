package com.alipay.pi.wechat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SecondaryWechatBindingCoordinatorTest {
    private val draft = WechatReplyRule(id = "rule", shortcutId = "", personKey = "", displayName = "Contact",
        agentId = "agent", route = SECONDARY_DISPLAY_ROUTE)
    private val contact = ObservedWechatContact("Contact", "wxid_verified")

    @Test fun unavailableObservationNeverBinds() = runBlocking {
        var writes = 0
        val coordinator = SecondaryWechatBindingCoordinator({ draft }, { _, _ -> writes++ },
            object : SecondaryWechatContactObserver { override suspend fun observe(rule: WechatReplyRule) = null }, { 1L })
        assertEquals(SecondaryWechatBindingState.Unavailable("rule"), coordinator.start("rule"))
        assertEquals(SecondaryWechatBindingState.Failed("rule"), coordinator.confirm("rule"))
        assertEquals(0, writes)
    }

    @Test fun confirmedObservationIsRecheckedAndPersistsDisabled() = runBlocking {
        var stored = draft
        var observations = 0
        val coordinator = SecondaryWechatBindingCoordinator({ stored }, { rule, id ->
            assertEquals(draft, rule)
            stored = rule.copy(secondaryWechatId = id)
        }, object : SecondaryWechatContactObserver {
            override suspend fun observe(rule: WechatReplyRule): ObservedWechatContact { observations++; return contact }
        }, { 1L })
        assertEquals(SecondaryWechatBindingState.NeedsConfirmation("rule", "Contact", "wxid_verified"), coordinator.start("rule"))
        assertEquals(SecondaryWechatBindingState.Bound("rule"), coordinator.confirm("rule"))
        assertEquals(2, observations)
        assertEquals(contact.wechatId, stored.secondaryWechatId)
        assertFalse(stored.enabled)
        assertEquals(SecondaryWechatBindingState.Failed("rule"), coordinator.confirm("rule"))
    }

    @Test fun expiredChangedOrMismatchedEvidenceCannotBind() = runBlocking {
        var time = 0L
        var stored = draft
        var observed = contact
        var writes = 0
        val coordinator = SecondaryWechatBindingCoordinator({ stored }, { _, _ -> writes++ },
            object : SecondaryWechatContactObserver { override suspend fun observe(rule: WechatReplyRule) = observed }, { time })
        coordinator.start("rule")
        time = SecondaryWechatBindingCoordinator.CONFIRMATION_WINDOW_MS
        assertEquals(SecondaryWechatBindingState.Failed("rule"), coordinator.confirm("rule"))
        time = 0
        coordinator.start("rule")
        stored = draft.copy(agentId = "other")
        assertEquals(SecondaryWechatBindingState.Failed("rule"), coordinator.confirm("rule"))
        stored = draft
        coordinator.start("rule")
        observed = contact.copy(wechatId = "different")
        assertEquals(SecondaryWechatBindingState.Failed("rule"), coordinator.confirm("rule"))
        observed = contact.copy(displayName = "Other")
        assertEquals(SecondaryWechatBindingState.Failed("rule"), coordinator.start("rule"))
        assertEquals(0, writes)
    }

    @Test fun confirmationThatExpiresDuringDeviceObservationDoesNotWrite() = runBlocking {
        var time = 0L
        var observations = 0
        var writes = 0
        val coordinator = SecondaryWechatBindingCoordinator({ draft }, { _, _ -> writes++ },
            object : SecondaryWechatContactObserver {
                override suspend fun observe(rule: WechatReplyRule): ObservedWechatContact {
                    if (++observations == 2) time = SecondaryWechatBindingCoordinator.CONFIRMATION_WINDOW_MS
                    return contact
                }
            }, { time })
        coordinator.start("rule")
        assertEquals(SecondaryWechatBindingState.Failed("rule"), coordinator.confirm("rule"))
        assertEquals(0, writes)
    }
}
