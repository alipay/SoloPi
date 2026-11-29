package com.alipay.pi.testing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.repository.RunningConfigRepository
import com.alipay.pi.data.repository.SkillConfigRepository
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.skill.Skill
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.ToolDefinition
import com.alipay.pi.skill.ToolResult
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StressWorkflowAccessInstrumentedTest {
    @Test fun unprotectedScreenRecordingCannotStartOrStop() = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("disposableStress") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ScreenRecordingRepository(context, Gson())
        assertNull(repository.activeSession())
        val coordinator = ScreenRecordingWorkflowCoordinator(context, repository, ScreenRecordingCommandCoordinator(context, repository),
            ScreenRecordingConsentCoordinator(TestOperationGate(), repository))
        val start = coordinator.execute(mapOf("action" to "start", "sessionId" to "test"), false)
        val stop = coordinator.execute(mapOf("action" to "stop", "sessionId" to "test"), false)
        assertEquals("mutation_transport_required", start.errorCode)
        assertEquals("mutation_transport_required", stop.errorCode)
        assertNull(repository.activeSession())
        assertTrue(coordinator.execute(mapOf("action" to "status"), false).success)
    }

    @Test fun unprotectedCallerCannotStartOrStopEvenWithValidSessionId() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val coordinator = StressWorkflowCoordinator(context, PerformanceStressController())
        val start = coordinator.execute(mapOf("action" to "start", "sessionId" to "test", "memory" to "1"), false)
        assertFalse(start.success)
        assertEquals("mutation_transport_required", start.errorCode)
        val stop = coordinator.execute(mapOf("action" to "stop", "sessionId" to "test"), false)
        assertFalse(stop.success)
        assertEquals("mutation_transport_required", stop.errorCode)
        assertNull(PerformanceStressService.gate.current())
        val status = coordinator.execute(mapOf("action" to "status"), false)
        assertTrue(status.success)
        assertEquals("idle", status.data.get("state").asString)
    }

    @Test fun protectedDispatchStillHonoursApprovalAndDisabledSkill() = runBlocking {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("disposableStress") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val gson = Gson()
        val settings = RunningConfigRepository(context, gson)
        val skillSettings = SkillConfigRepository(context, gson)
        val original = settings.runningConfigFlow.first()
        val id = "test-protected-scheme-owner"
        val wasDisabled = id in skillSettings.disabledSkillIdsFlow.first()
        val registry = SkillRegistry(skillSettings, settings)
        registry.register(object : Skill {
            override val id = id
            override fun getToolDefinitions() = listOf(ToolDefinition("execute_solopi_scheme", "test", JsonObject()))
            override suspend fun execute(toolCall: ToolCall) = ToolResult(toolCall.id, "executed")
        })
        val call = ToolCall("test", "execute_solopi_scheme", JsonObject())
        try {
            skillSettings.setSkillEnabled(id, true)
            settings.updateRunningConfig { it.copy(approvalLevel = "STRICT") }
            val blocked = registry.executeProtectedScheme(call)
            assertTrue(blocked.isError)
            assertTrue(blocked.content.startsWith("APPROVAL_REQUIRED"))
            settings.updateRunningConfig { it.copy(approvalLevel = "AUTO") }
            assertFalse(registry.executeProtectedScheme(call).isError)
            skillSettings.setSkillEnabled(id, false)
            repeat(50) { if (!registry.isSkillEnabled(id)) return@repeat; delay(20) }
            assertTrue(registry.executeProtectedScheme(call).isError)
        } finally {
            settings.saveRunningConfig(original)
            skillSettings.setSkillEnabled(id, !wasDisabled)
        }
    }
}
