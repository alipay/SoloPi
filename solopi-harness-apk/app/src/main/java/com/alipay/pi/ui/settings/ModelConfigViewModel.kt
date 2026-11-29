package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.model.ModelProfile
import com.alipay.pi.data.repository.ConfigRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ModelConfigViewModel @Inject constructor(
    private val configRepository: ConfigRepository
) : ViewModel() {

    val profiles: StateFlow<List<ModelProfile>> = configRepository.profilesFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeProfileId: StateFlow<String?> = configRepository.activeProfileFlow
        .map { it?.id }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun setActiveModel(id: String) {
        viewModelScope.launch { configRepository.setActiveModelId(id) }
    }

    fun setDefault(id: String) {
        viewModelScope.launch { configRepository.setDefault(id) }
    }

    fun deleteProfile(profile: ModelProfile) {
        viewModelScope.launch {
            val current = profiles.value
            if (current.size <= 1) return@launch
            configRepository.deleteProfile(profile.id)
        }
    }
}
