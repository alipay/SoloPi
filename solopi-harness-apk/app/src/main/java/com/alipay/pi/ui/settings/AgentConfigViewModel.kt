package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.model.AgentConfig
import com.alipay.pi.data.repository.AgentConfigRepository
import com.alipay.pi.wechat.WechatReplyRule
import com.alipay.pi.wechat.WechatReplyRuleRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

@HiltViewModel
class AgentConfigViewModel @Inject constructor(
    private val agentConfigRepository: AgentConfigRepository,
    private val replyRules: WechatReplyRuleRepository,
) : ViewModel() {

    val agents: StateFlow<List<AgentConfig>> = agentConfigRepository.agentsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeAgentId: StateFlow<String?> = agentConfigRepository.activeAgentFlow
        .map { it?.id }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val orphanRules: StateFlow<List<WechatReplyRule>?> = combine(agentConfigRepository.agentsFlow, replyRules.rules) { agents, rules ->
        findOrphanRules(agents, rules)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _operationError = MutableStateFlow<AgentConfigError?>(null)
    internal val operationError = _operationError.asStateFlow()

    fun clearError() { _operationError.value = null }

    fun setActiveAgent(id: String) {
        viewModelScope.launch { agentConfigRepository.setActiveAgentId(id) }
    }

    fun deleteAgent(agent: AgentConfig) {
        viewModelScope.launch {
            try {
                if (replyRules.rules.first().any { it.agentId == agent.id }) {
                    _operationError.value = AgentConfigError.HAS_RULES
                    return@launch
                }
                agentConfigRepository.deleteAgent(agent.id)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _operationError.value = AgentConfigError.FAILED }
        }
    }

    fun reassignOrphan(rule: WechatReplyRule, agentId: String) = updateRules {
        val agents = agentConfigRepository.agentsFlow.first()
        val current = replyRules.rules.first().singleOrNull { it.id == rule.id }
        check(current != null && agents.none { it.id == current.agentId } && agents.any { it.id == agentId })
        replyRules.upsert(current.copy(agentId = agentId))
    }

    fun deleteOrphan(rule: WechatReplyRule) = updateRules {
        val agents = agentConfigRepository.agentsFlow.first()
        val current = replyRules.rules.first().singleOrNull { it.id == rule.id }
        check(current != null && agents.none { it.id == current.agentId })
        replyRules.delete(current.id)
    }

    private fun updateRules(action: suspend () -> Unit) {
        viewModelScope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (_: Exception) { _operationError.value = AgentConfigError.FAILED }
        }
    }

    init {
        // Ensure default agent exists
        viewModelScope.launch { agentConfigRepository.ensureDefaultAgent() }
    }
}

internal enum class AgentConfigError { HAS_RULES, FAILED }

internal fun findOrphanRules(agents: List<AgentConfig>, rules: List<WechatReplyRule>): List<WechatReplyRule> {
    val ids = agents.mapTo(mutableSetOf()) { it.id }
    return rules.filter { it.agentId !in ids }
}
