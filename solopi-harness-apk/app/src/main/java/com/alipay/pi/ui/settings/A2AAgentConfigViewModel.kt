package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.a2a.A2AAgentCard
import com.alipay.pi.a2a.A2AAgentConfigStore
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.data.model.ModelProfile
import com.alipay.pi.data.repository.ConfigRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs the A2A specialist config screen. Exposes the 5 built-in specialist cards, the available
 * model profiles (for the per-agent model picker), and the persisted per-agent overrides — and
 * persists edits through [A2AAgentConfigStore]. This is the UI for "每个 Agent 独立配置模型与身份".
 */
@HiltViewModel
class A2AAgentConfigViewModel @Inject constructor(
    private val configStore: A2AAgentConfigStore,
    private val configRepository: ConfigRepository
) : ViewModel() {

    /** The 6 built-in A2A specialists (metadata only — the handlers live in a2a/agents). */
    val specialists: List<A2AAgentCard> = listOf(
        card(A2ARole.DISPATCHER, "任务分发 Agent", "解析测试目标、调度执行/性能/断言/修正各 Agent 并汇总结果"),
        card(A2ARole.EXECUTOR, "执行用例 Agent", "执行测试用例步骤，确定性，无需 LLM"),
        card(A2ARole.PERFORMANCE, "性能采集 Agent", "采集内存/CPU/帧率/网络/电池，确定性，无需 LLM"),
        card(A2ARole.ASSERTOR, "断言 Agent", "判定步骤是否符合预期，截图视觉判定 + UI 树/文本断言"),
        card(A2ARole.CORRECTOR, "用例修正 Agent", "分析失败步骤并提出修正建议（需 LLM）"),
        card(A2ARole.LOGCAT_ANALYZER, "日志分析 Agent", "采集 Logcat 日志并使用 LLM 生成 AI 总结")
    )

    private fun card(id: String, name: String, desc: String) = A2AAgentCard(
        id = id, name = name, role = id, description = desc, isLocal = true
    )

    /** Available model profiles for the per-agent picker. */
    val profiles: StateFlow<List<ModelProfile>> = configRepository.profilesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** One row of UI state: agent card + current overrides + resolved display info. */
    data class AgentRow(
        val card: A2AAgentCard,
        val overrides: A2AAgentConfigStore.Overrides,
        val profileName: String?   // display name of the selected profile, or "跟随全局"
    )

    val rows: StateFlow<List<AgentRow>> =
        combine(configStore.overridesFlow, configRepository.profilesFlow) { overrides, profiles ->
            specialists.map { c ->
                val ov = overrides[c.id] ?: A2AAgentConfigStore.Overrides()
                val pid = ov.modelProfileId
                val pname = pid?.let { id -> profiles.firstOrNull { it.id == id }?.displayName }
                AgentRow(c, ov, pname)
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), specialists.map {
            AgentRow(it, A2AAgentConfigStore.Overrides(), null)
        })

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()
    fun consumeToast() { _toast.value = null }

    /** Save modelProfileId (null = follow global active) for one agent. */
    fun setModel(agentId: String, profileId: String?) {
        viewModelScope.launch {
            val cur = configStore.get(agentId)
            configStore.set(agentId, cur.copy(modelProfileId = profileId))
            _toast.value = if (profileId == null) "已设为跟随全局模型" else "模型已更新"
        }
    }

    /** Save the identity prompt override for one agent. Blank = reset to built-in default. */
    fun setPrompt(agentId: String, prompt: String) {
        viewModelScope.launch {
            val cur = configStore.get(agentId)
            configStore.set(agentId, cur.copy(systemPrompt = prompt.ifBlank { null }))
            _toast.value = "身份提示已更新"
        }
    }

    /** Whether this agent even uses an LLM (Dispatcher/Assertor/Corrector/LogcatAnalyzer do). */
    fun usesLlm(agentId: String): Boolean =
        agentId in setOf(A2ARole.DISPATCHER, A2ARole.ASSERTOR, A2ARole.CORRECTOR, A2ARole.LOGCAT_ANALYZER)
}
