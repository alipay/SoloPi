package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.R
import com.alipay.pi.data.db.MemoryEntity
import com.alipay.pi.data.repository.ConfigRepository
import kotlinx.coroutines.flow.map
import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.memory.MemoryPreferences
import com.alipay.pi.memory.MemorySettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class MemoryManagementState(
    val memories: List<MemoryEntity> = emptyList(),
    val searchQuery: String = "",
    val selectedAgentId: String? = null,
    val agentIds: List<String> = emptyList(),
    val isEditing: Boolean = false,
    val editingMemory: MemoryEntity? = null,
    val totalCount: Int = 0,
    val isLoading: Boolean = true
)

@HiltViewModel
class MemoryManagementViewModel @Inject constructor(
    private val memoryManager: MemoryManager,
    private val preferences: MemoryPreferences,
    configs: ConfigRepository
) : ViewModel() {

    val settings = preferences.settings.catch { emit(MemorySettings(useMemory = false, autoRemember = false)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val extractionModels = configs.profilesFlow.map { profiles ->
        profiles.associate { it.id to it.displayName.ifBlank { it.modelName } }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    fun setExtractionModel(id: String?) = change { preferences.setExtractionModel(id) }

    private val _actionError = MutableStateFlow<Int?>(null)
    val actionError: StateFlow<Int?> = _actionError

    fun clearActionError() { _actionError.value = null }
    fun setUseMemory(enabled: Boolean) = change { preferences.setUseMemory(enabled) }
    fun setAutoRemember(enabled: Boolean) = change { preferences.setAutoRemember(enabled) }
    fun pinMemory(memory: MemoryEntity) = change { memoryManager.setPinned(memory.id, !memory.pinned) }
    fun approveMemory(memory: MemoryEntity) = change {
        if (!memoryManager.approve(memory.id, memory.updatedAt)) _actionError.value = R.string.memory_notice_stale
    }
    fun discardMemory(memory: MemoryEntity) = change {
        if (!memoryManager.discardPending(memory.id, memory.updatedAt)) _actionError.value = R.string.memory_notice_stale
    }

    private fun change(action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _actionError.value = R.string.memory_action_failed
            }
        }
    }

    private val _memories = MutableStateFlow<List<MemoryEntity>>(emptyList())
    private val _searchQuery = MutableStateFlow("")
    private val _selectedAgentId = MutableStateFlow<String?>(null)
    private val _agentIds = MutableStateFlow<List<String>>(emptyList())
    private val _isEditing = MutableStateFlow(false)
    private val _editingMemory = MutableStateFlow<MemoryEntity?>(null)
    private val _totalCount = MutableStateFlow(0)
    private val _isLoading = MutableStateFlow(true)

    val state: StateFlow<MemoryManagementState> = combine(
        _memories, _searchQuery, _selectedAgentId, _agentIds,
        _isEditing, _editingMemory, _totalCount, _isLoading
    ) { arr: Array<Any?> ->
        @Suppress("UNCHECKED_CAST")
        MemoryManagementState(
            memories = arr[0] as List<MemoryEntity>,
            searchQuery = arr[1] as String,
            selectedAgentId = arr[2] as String?,
            agentIds = arr[3] as List<String>,
            isEditing = arr[4] as Boolean,
            editingMemory = arr[5] as MemoryEntity?,
            totalCount = arr[6] as Int,
            isLoading = arr[7] as Boolean
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), MemoryManagementState())

    init {
        loadMemories()
        // Listen for memory changes
        viewModelScope.launch {
            memoryManager.memoryChanged.collect {
                loadMemories()
            }
        }
    }

    fun loadMemories() {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val allMemories = memoryManager.listAllAgents()
                _memories.value = allMemories
                _totalCount.value = allMemories.size
                _agentIds.value = allMemories.map { it.agentId }.distinct()
                applyFilter()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _actionError.value = R.string.memory_action_failed
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        applyFilter()
    }

    fun selectAgent(agentId: String?) {
        _selectedAgentId.value = agentId
        applyFilter()
    }

    private fun applyFilter() {
        viewModelScope.launch {
            val query = _searchQuery.value
            val agentId = _selectedAgentId.value

            val filtered = if (query.isNotBlank()) {
                memoryManager.searchGlobal(query, maxResults = 100)
                    .let { list ->
                        if (agentId != null) list.filter { it.agentId == agentId }
                        else list
                    }
            } else if (agentId != null) {
                memoryManager.listAll(agentId)
            } else {
                memoryManager.listAllAgents()
            }
            _memories.value = filtered
        }
    }

    fun deleteMemory(id: String) {
        change {
            memoryManager.delete(id)
        }
    }

    fun deleteAllMemories() {
        change {
            memoryManager.deleteAll()
        }
    }

    fun deleteMemoriesByAgent(agentId: String) {
        change {
            memoryManager.deleteByAgent(agentId)
        }
    }

    fun startEditing(memory: MemoryEntity) {
        _isEditing.value = true
        _editingMemory.value = memory
    }

    fun cancelEditing() {
        _isEditing.value = false
        _editingMemory.value = null
    }

    fun saveEditing(topic: String, content: String, keywords: String, scope: String, type: String) {
        change {
            val memory = _editingMemory.value ?: return@change
            val updated = memoryManager.update(memory.copy(
                topic = topic,
                content = content,
                keywords = keywords,
                scope = scope,
                type = type
            ))
            if (!updated) {
                _actionError.value = R.string.memory_notice_stale
                return@change
            }
            _isEditing.value = false
            _editingMemory.value = null
        }
    }

    fun addMemory(topic: String, content: String, keywords: String, scope: String, type: String, agentId: String) {
        change {
            memoryManager.upsert(
                topic = topic,
                content = content,
                keywords = keywords,
                scope = scope,
                type = type,
                agentId = agentId
            )
        }
    }
}