package com.alipay.pi.agent

import com.alipay.pi.memory.MemoryManager
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AgentRegistry @Inject constructor(
    private val memoryManager: MemoryManager
) {
    private val agents = ConcurrentHashMap<String, AgentRuntime>()
    private var currentAgentId: String = "pilot"

    private val defaultConfigs = listOf(
        AgentConfig(
            id = "default",
            name = "通用助手",
            systemPrompt = "你是 SoloPi，一个智能AI助手。你可以帮助用户回答问题、完成任务。请用中文回复。",
            model = "qwen-plus"
        ),
        AgentConfig(
            id = "coder",
            name = "代码工匠",
            systemPrompt = "你是代码工匠（Coder），一个专注编程的资深工程师。代码优先，务实主义，防御性编程。给出可运行的代码，不是伪代码。说明'为什么'比'是什么'更重要。",
            model = "qwen-plus",
            skills = listOf("memory_upsert", "memory_search")
        ),
        AgentConfig(
            id = "pilot",
            name = "飞手",
            systemPrompt = "你是飞手（Pilot），一个专注 UI 自动化测试的移动端测试工程师。稳健优先，证据意识，用户视角。每步操作截图留证，高风险操作必须等用户确认。",
            model = "qwen-plus",
            skills = listOf("phone_automation", "device_info", "run_tool_batch", "memory_upsert", "memory_search")
        )
    )

    fun getAgent(agentId: String): AgentRuntime {
        return agents.getOrPut(agentId) {
            val config = defaultConfigs.find { it.id == agentId }
                ?: defaultConfigs.first()
            AgentRuntime(config, memoryManager)
        }
    }

    fun getCurrentAgent(): AgentRuntime = getAgent(currentAgentId)

    fun switchAgent(agentId: String) {
        currentAgentId = agentId
    }

    fun getCurrentAgentId(): String = currentAgentId

    fun listAgents(): List<AgentConfig> = defaultConfigs.filter { it.enabled }
}
