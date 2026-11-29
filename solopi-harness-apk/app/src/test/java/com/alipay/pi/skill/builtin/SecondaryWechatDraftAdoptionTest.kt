package com.alipay.pi.skill.builtin

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SecondaryWechatDraftAdoptionTest {
    @Test fun acceptsOnlyAfterCheckingSameConnectionBeforeAndAfterOcr() = runBlocking {
        val calls = mutableListOf<String>()
        val result = validateWechatDraftAdoption(
            locked = { calls += "lock"; false },
            current = { calls += "current"; true },
            review = { calls += "review"; true },
        )
        assertEquals(SecondaryWechatDraftAdoptionResult.READY, result)
        assertEquals(listOf("lock", "current", "review", "lock", "current"), calls)
    }

    @Test fun changedInputOrFailedOcrCannotAdoptDraft() = runBlocking {
        var checks = 0
        assertEquals(SecondaryWechatDraftAdoptionResult.CHANGED,
            validateWechatDraftAdoption({ false }, { ++checks == 1 }, { true }))
        checks = 0
        assertEquals(SecondaryWechatDraftAdoptionResult.REVIEW_REJECTED,
            validateWechatDraftAdoption({ false }, { checks++; true }, { false }))
        assertEquals(1, checks)
    }

    @Test fun unresolvedSendBlocksBeforeOrAfterOcr() = runBlocking {
        var reviews = 0
        assertEquals(SecondaryWechatDraftAdoptionResult.LOCKED,
            validateWechatDraftAdoption({ true }, { true }, { reviews++; true }))
        assertEquals(0, reviews)
        var locks = 0
        assertEquals(SecondaryWechatDraftAdoptionResult.LOCKED,
            validateWechatDraftAdoption({ ++locks == 2 }, { true }, { reviews++; true }))
        assertEquals(1, reviews)
    }
}
