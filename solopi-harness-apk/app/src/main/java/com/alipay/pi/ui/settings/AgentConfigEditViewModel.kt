package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.model.AgentConfig
import com.alipay.pi.data.repository.AgentConfigRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AgentConfigEditViewModel @Inject constructor(
    private val agentConfigRepository: AgentConfigRepository
) : ViewModel() {

    private var editingAgentId: String? = null
    private var initialized = false

    private val _loadedAgentId = MutableStateFlow<String?>(null)
    val loadedAgentId: StateFlow<String?> = _loadedAgentId

    private val _name = MutableStateFlow("")
    val name: StateFlow<String> = _name

    private val _description = MutableStateFlow("")
    val description: StateFlow<String> = _description

    private val _agentsMd = MutableStateFlow("")
    val agentsMd: StateFlow<String> = _agentsMd

    private val _soulMd = MutableStateFlow("")
    val soulMd: StateFlow<String> = _soulMd

    private val _profileMd = MutableStateFlow("")
    val profileMd: StateFlow<String> = _profileMd

    private val _isSaved = MutableStateFlow(false)
    val isSaved: StateFlow<Boolean> = _isSaved

    fun loadAgent(agentId: String?) {
        if (initialized && editingAgentId == agentId) return
        initialized = true
        editingAgentId = agentId
        _loadedAgentId.value = null
        if (agentId == null) {
            // New agent: load defaults
            _agentsMd.value = AgentConfig.DEFAULT_AGENTS_MD
            _soulMd.value = AgentConfig.DEFAULT_SOUL_MD
            _profileMd.value = AgentConfig.DEFAULT_PROFILE_MD
            return
        }
        viewModelScope.launch {
            val agents = agentConfigRepository.agentsFlow.first()
            val agent = agents.find { it.id == agentId } ?: return@launch
            _name.value = agent.name
            _description.value = agent.description
            _agentsMd.value = agent.agentsMd
            _soulMd.value = agent.soulMd
            _profileMd.value = agent.profileMd
            _loadedAgentId.value = agent.id
        }
    }

    fun onNameChanged(v: String) { _name.value = v }
    fun onDescriptionChanged(v: String) { _description.value = v }
    fun onAgentsMdChanged(v: String) { _agentsMd.value = v }
    fun onSoulMdChanged(v: String) { _soulMd.value = v }
    fun onProfileMdChanged(v: String) { _profileMd.value = v }

    fun save() {
        val name = _name.value.trim()
        if (name.isBlank()) return

        viewModelScope.launch {
            if (editingAgentId != null) {
                val agents = agentConfigRepository.agentsFlow.first()
                val existing = agents.find { it.id == editingAgentId }
                val updated = (existing ?: AgentConfig()).copy(
                    name = name,
                    description = _description.value.trim(),
                    agentsMd = _agentsMd.value.trim(),
                    soulMd = _soulMd.value.trim(),
                    profileMd = _profileMd.value.trim(),
                    updatedAt = System.currentTimeMillis()
                )
                agentConfigRepository.updateAgent(updated)
            } else {
                val agent = AgentConfig(
                    name = name,
                    description = _description.value.trim(),
                    agentsMd = _agentsMd.value.trim(),
                    soulMd = _soulMd.value.trim(),
                    profileMd = _profileMd.value.trim()
                )
                agentConfigRepository.addAgent(agent)
            }
            _isSaved.value = true
        }
    }
}
