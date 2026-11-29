package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.model.RunningConfig
import com.alipay.pi.data.repository.RunningConfigRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class RunningConfigViewModel @Inject constructor(
    private val runningConfigRepository: RunningConfigRepository
) : ViewModel() {

    val runningConfig: StateFlow<RunningConfig> = runningConfigRepository.runningConfigFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), RunningConfig())

    fun updateConfig(transform: (RunningConfig) -> RunningConfig) {
        viewModelScope.launch {
            runningConfigRepository.updateRunningConfig(transform)
        }
    }

    fun saveConfig(config: RunningConfig) {
        viewModelScope.launch {
            runningConfigRepository.saveRunningConfig(config)
        }
    }
}
