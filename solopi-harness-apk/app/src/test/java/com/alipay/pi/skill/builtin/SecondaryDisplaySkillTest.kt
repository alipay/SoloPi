package com.alipay.pi.skill.builtin

import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.alipay.pi.testing.TestOperationGate
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryDisplaySkillTest {
    private class FakePhoneSkill : Skill {
        override val id = "fake_phone"
        val calls = mutableListOf<ToolCall>()
        override fun getToolDefinitions() = listOf(
            ToolDefinition("phone_open_app", "Use phone_click", JsonObject()),
            ToolDefinition("phone_click", "Click", JsonObject().apply {
                add("properties", JsonObject().apply {
                    add("x", JsonObject().apply { addProperty("description", "Use phone_screenshot dimensions") })
                })
            }),
            ToolDefinition("phone_shell", "Shell", JsonObject())
        )
        override suspend fun execute(toolCall: ToolCall): ToolResult {
            calls.add(toolCall)
            return ToolResult(toolCall.id, "ok")
        }
    }

    @Test fun definitionsExposeOnlyFixedSafeAliases() {
        val skill = SecondaryDisplaySkill(FakePhoneSkill(), TestOperationGate())
        val definitions = skill.getToolDefinitions()
        assertEquals(listOf("secondary_open_app", "secondary_click"), definitions.map { it.name })
        assertTrue(definitions.first().description.contains("secondary_click"))
        assertEquals("Use secondary_screenshot dimensions", definitions[1].parameters.getAsJsonObject("properties")
            .getAsJsonObject("x").get("description").asString)
    }

    @Test fun delegateRunsOnlyInSecondaryContext() = runBlocking {
        val delegate = FakePhoneSkill()
        val skill = SecondaryDisplaySkill(delegate, TestOperationGate())
        val call = ToolCall("id", "secondary_click", JsonObject())
        assertTrue(skill.execute(call).isError)
        assertTrue(delegate.calls.isEmpty())
        val context = DisplayControlContext { Result.failure(IllegalStateException("not used")) }
        val result = withContext(context) { skill.execute(call) }
        assertFalse(result.isError)
        assertEquals("phone_click", delegate.calls.single().name)
        assertEquals("id", delegate.calls.single().id)
        assertTrue(withContext(context) { skill.execute(call.copy(name = "secondary_shell")) }.isError)
        assertEquals(1, delegate.calls.size)
    }

    @Test fun agentAndSecondaryCallsExcludeEachOtherAndCancellationReleasesLease() = runBlocking {
        val gate = TestOperationGate()
        val entered = CompletableDeferred<Unit>()
        val continueCall = CompletableDeferred<Unit>()
        val delegate = object : Skill {
            override val id = "fake_phone"
            override fun getToolDefinitions() = emptyList<ToolDefinition>()
            override suspend fun execute(toolCall: ToolCall): ToolResult {
                entered.complete(Unit)
                continueCall.await()
                return ToolResult(toolCall.id, "ok")
            }
        }
        val skill = SecondaryDisplaySkill(delegate, gate)
        val context = DisplayControlContext { Result.failure(IllegalStateException("not used")) }
        val call = ToolCall("id", "secondary_get_ui_tree", JsonObject())
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(withContext(context) { skill.execute(call) }.isError)
        assertFalse(entered.isCompleted)
        assertTrue(gate.finishAgent("agent"))
        val pending = async(context) { skill.execute(call) }
        entered.await()
        assertFalse(gate.tryStartAgent("agent"))
        pending.cancel()
        try { pending.await() } catch (_: kotlinx.coroutines.CancellationException) { }
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }

    @Test fun delegatedPhoneActionCanHoldItsOwnLeaseInsideAliasLease() = runBlocking {
        val gate = TestOperationGate()
        val delegate = object : Skill {
            override val id = "fake_phone"
            override fun getToolDefinitions() = emptyList<ToolDefinition>()
            override suspend fun execute(toolCall: ToolCall): ToolResult {
                val inner = requireNotNull(gate.tryStartPhoneAction())
                try { assertFalse(gate.tryStartAgent("agent")) } finally { inner.close() }
                return ToolResult(toolCall.id, "ok")
            }
        }
        val skill = SecondaryDisplaySkill(delegate, gate)
        val context = DisplayControlContext { Result.failure(IllegalStateException("not used")) }
        assertFalse(withContext(context) { skill.execute(ToolCall("id", "secondary_click", JsonObject())) }.isError)
        assertTrue(gate.tryStartAgent("agent"))
        assertTrue(gate.finishAgent("agent"))
    }
}
