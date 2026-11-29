package com.alipay.pi.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.data.model.SoloPiSettings
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SoloPiSettingsViewModel @Inject constructor(
    private val repository: SoloPiSettingsRepository
) : ViewModel() {

    val settings: StateFlow<SoloPiSettings> = repository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SoloPiSettings())

    fun update(transform: (SoloPiSettings) -> SoloPiSettings) {
        viewModelScope.launch {
            repository.updateSetting(transform)
        }
    }
}