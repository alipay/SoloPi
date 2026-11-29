package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryEntity
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun testMemoryCodec() = MemoryRecordCodec(Gson(), encrypt = { _, text -> text }, decrypt = { _, text -> text })

class MemoryWriteRulesTest {
    @Test
    fun stableUserQuotesCanBeStoredWithoutInventingDetails() {
        val user = "我平时点外卖不要香菜"
        assertEquals(user, MemoryWriteRules.providedQuote(user, user))
        assertTrue(MemoryWriteRules.permitsWrite("takeout", "用户点外卖不要香菜", "外卖,香菜", user))
        assertFalse(MemoryWriteRules.permitsWrite("takeout", "用户点外卖不要葱", "外卖", user))
        assertNull(MemoryWriteRules.providedQuote(user, "截图里显示了另一个地址"))
        assertFalse(MemoryWriteRules.permitsWrite("time", "用户住在深圳", "深圳", "我打算去深圳旅游"))
    }

    @Test
    fun credentialsAndTemporaryRequestsAreRejected() {
        listOf("验证码 １ ２ ３ ４", "密码是 words!", "API key: examplecredentials", "Bearer exampletoken_12345",
            "支付卡 4111 1111 1111 1111", "身份证 11010519491231002X").forEach {
            assertTrue("Expected credential filtering for a synthetic fixture", MemoryWriteRules.sensitive(it))
        }
        assertFalse(MemoryWriteRules.sensitive("我的手机号是 13812345678"))
        assertFalse(MemoryWriteRules.permitsWrite("takeout", "外卖不要香菜", "", "这次外卖不要香菜"))
        assertTrue(MemoryWriteRules.blocksSave("别记住这句话：我喜欢吃香菜"))
        assertFalse(MemoryWriteRules.forgets("不要删掉外卖偏好"))
        assertFalse(MemoryWriteRules.forgets("删除所有记忆"))
        assertTrue(MemoryWriteRules.forgets("忘掉外卖偏好"))
    }

    @Test
    fun workflowInstructionsRequireApprovalEvenIfTheModelSaysPreference() {
        assertEquals("procedure", MemoryWriteRules.kind("preference", "以后导出先检查再压缩", "导出先检查再压缩"))
        assertEquals("preference", MemoryWriteRules.kind("preference", "我平时不吃香菜", "不吃香菜"))
    }

    @Test
    fun recallUsesAllActiveEntriesWhenSmallAndPrioritizesPinsUnderBudget() {
        val pinned = record("first", "A short pinned memory", pinned = true)
        val pending = record("pending", "unique-private-draft", pending = true)
        val other = record("unrelated", "coffee")
        val full = ChatMemoryContext.build(listOf(pinned, pending, other), emptyList(), "export")
        assertTrue(full.contains("coffee"))
        assertFalse(full.contains("unique-private-draft"))
        val long = List(80) { record("long-$it", "unrelated background ".repeat(20)) }
        val oversized = record("old-pinned", "legacy oversized ".repeat(300), pinned = true)
        val limited = ChatMemoryContext.build(long + oversized + pinned + pending + record("export", "export format"), emptyList(), "export")
        assertTrue(limited.contains("A short pinned memory"))
        assertTrue(limited.contains("export format"))
        assertFalse(limited.contains("unrelated background"))
        assertFalse(limited.contains("legacy oversized"))
    }

    private fun record(topic: String, content: String, pinned: Boolean = false, pending: Boolean = false) = MemoryEntity(
        topic = topic, content = content, scope = "user", type = "fact", keywords = "", agentId = "agent",
        pending = pending, pinned = pinned
    )
}
