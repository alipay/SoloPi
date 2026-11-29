package com.alipay.pi.skill.builtin

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.testing.TestOperationGate
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecondaryWechatGateInstrumentedTest {
    @Test fun agentSessionBlocksWechatOperationsBeforeAnyDisplayOrInputAccess() = runBlocking {
        val gate = TestOperationGate()
        val skill = SecondaryWechatManualSkill(gate)
        assertTrue(gate.tryStartAgent("test-agent"))
        for (name in listOf("secondary_wechat_prepare_message", "secondary_wechat_write_message",
            "secondary_wechat_adopt_draft", "secondary_wechat_send_prepared", "secondary_wechat_cancel_prepared")) {
            val result = skill.execute(ToolCall("test", name, JsonObject()))
            assertTrue(result.isError)
            assertEquals("agent_session_active", JsonParser.parseString(result.content).asJsonObject.get("status").asString)
        }
        assertTrue(gate.finishAgent("test-agent"))
        val available = skill.execute(ToolCall("test", "secondary_wechat_prepare_message", JsonObject()))
        assertTrue(available.isError)
        assertTrue(gate.tryStartAgent("test-agent"))
        assertTrue(gate.finishAgent("test-agent"))
    }
}
