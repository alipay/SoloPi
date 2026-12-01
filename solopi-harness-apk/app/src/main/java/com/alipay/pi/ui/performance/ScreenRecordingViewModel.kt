package com.alipay.pi.ui.performance

import android.app.Application
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.R
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingSession
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.testing.ScreenRecordingAnalyzer
import com.alipay.pi.testing.ScreenRecordingConsentCoordinator
import com.alipay.pi.testing.ScreenRecordingService
import com.alipay.pi.testing.ScreenRecordingUploader
import com.alipay.pi.ui.UiMessage
import com.alipay.pi.ui.setup.PermissionSetupNavigator
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class ScreenRecordingViewModel @Inject constructor(
    private val repository: ScreenRecordingRepository,
    private val analyzer: ScreenRecordingAnalyzer,
    private val uploader: ScreenRecordingUploader,
    private val application: Application,
    private val consent: ScreenRecordingConsentCoordinator,
    private val permissionSetup: PermissionSetupNavigator,
) : ViewModel() {
    data class State(
        val config: ScreenRecordingConfig,
        val recordings: List<ScreenRecordingSession> = emptyList(),
        val selectedId: String? = null,
        val isBusy: Boolean = false,
        val error: UiMessage? = null,
        val message: UiMessage? = null
    ) {
        val active: ScreenRecordingSession?
            get() = recordings.firstOrNull {
                it.status == ScreenRecordingStatus.PENDING_PERMISSION || it.status == ScreenRecordingStatus.STARTING ||
                    it.status == ScreenRecordingStatus.RECORDING
            }
        val selected: ScreenRecordingSession?
            get() = recordings.firstOrNull { it.id == selectedId } ?: recordings.firstOrNull()
    }

    private val mutableState = MutableStateFlow(
        State(
            config = ScreenRecordingConfig(name = application.getString(R.string.screen_record_default_name)),
            recordings = repository.sessionsFlow.value
        )
    )
    val state: StateFlow<State> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.sessionsFlow.collect { recordings ->
                mutableState.update { current ->
                    val selected = current.selectedId?.takeIf { id -> recordings.any { it.id == id } }
                        ?: recordings.firstOrNull()?.id
                    current.copy(recordings = recordings, selectedId = selected)
                }
            }
        }
    }

    fun setName(value: String) = mutableState.update {
        it.copy(config = it.config.copy(name = value.take(120)), error = null)
    }

    fun setDifferenceThreshold(value: Double) = mutableState.update {
        it.copy(config = it.config.copy(differenceThresholdPercent = value.coerceIn(0.05, 10.0)), error = null)
    }

    fun setVideoOptions(options: ScreenRecordingConfig) = mutableState.update {
        if (it.active != null || it.isBusy) it else it.copy(config = it.config.copy(
            frameRate = options.frameRate,
            outputWidth = options.outputWidth,
            outputHeight = options.outputHeight,
            bitrateKbps = options.bitrateKbps,
            encoderName = options.encoderName
        ), error = null)
    }

    fun select(id: String) = mutableState.update { it.copy(selectedId = id, error = null, message = null) }

    fun start(manualTarget: String? = null, coldStartTarget: String? = null) {
        val snapshot = mutableState.value
        if (snapshot.active != null || snapshot.isBusy) return
        viewModelScope.launch {
            runOperation {
                val config = snapshot.config.copy(
                    manualResponseTarget = manualTarget,
                    coldStartTarget = coldStartTarget
                ).let { if (coldStartTarget == null) it else it.copy(maxDurationSeconds = 20) }.validated()
                val target = coldStartTarget ?: manualTarget
                if (target != null) {
                    val unavailable = if (coldStartTarget != null) R.string.perf_cold_start_unavailable
                        else R.string.screen_record_manual_unavailable
                    check(target != application.packageName &&
                        application.packageManager.getLaunchIntentForPackage(target) != null) {
                        application.getString(unavailable)
                    }
                    val required = listOf(CapabilityPermission.LOCAL_ADB, CapabilityPermission.OVERLAY) +
                        if (manualTarget == null) emptyList() else listOf(CapabilityPermission.ACCESSIBILITY)
                    val missing = required.firstOrNull(permissionSetup::needsPermission)
                    if (missing != null) {
                        mutableState.update { it.copy(error = UiMessage.Plain(permissionSetup.blockedMessage(missing))) }
                        permissionSetup.openMissing(missing)
                        return@runOperation
                    }
                    check(manualTarget == null || AccessibilityCoreService.isRunning()) {
                        application.getString(unavailable)
                    }
                }
                val session = repository.reserve(config)
                try {
                    consent.launch(application, session.id, config)
                } catch (error: Exception) {
                    repository.failPending(
                        session.id,
                        "permission_ui_unavailable",
                        error.message ?: application.getString(R.string.screen_record_error_permission_ui)
                    )
                    throw error
                }
                mutableState.update {
                    it.copy(
                        selectedId = session.id,
                        message = message(R.string.screen_record_permission_pending)
                    )
                }
            }
        }
    }

    fun markAction() {
        val active = mutableState.value.active ?: return
        if (active.config.coldStartTarget != null) return
        viewModelScope.launch {
            runOperation {
                val marked = repository.markAction(active.id)
                mutableState.update {
                    it.copy(
                        message = message(
                            R.string.screen_record_action_marked,
                            marked.actionOffsetMs ?: 0
                        )
                    )
                }
            }
        }
    }

    fun stop() {
        val active = mutableState.value.active ?: return
        if (active.status != ScreenRecordingStatus.RECORDING) return
        viewModelScope.launch {
            runOperation {
                ScreenRecordingService.stop(application, active.id)
                repeat(120) {
                    delay(100L)
                    val current = repository.getSession(active.id)
                        ?: throw UiMessageException(message(R.string.screen_record_error_missing))
                    if (!current.status.isActive()) {
                        mutableState.update {
                            it.copy(message = message(R.string.screen_record_stopped))
                        }
                        return@runOperation
                    }
                }
                throw UiMessageException(message(R.string.screen_record_error_stop_timeout))
            }
        }
    }

    fun analyzeSelected() {
        val selected = mutableState.value.selected ?: return
        viewModelScope.launch {
            runOperation {
                val analysis = analyzer.analyzeAndPersist(selected.id)
                val result = analysis.settledResponseTimeMs?.let {
                    message(R.string.screen_record_analysis_settled, it)
                } ?: analysis.firstResponseTimeMs?.let {
                    message(R.string.screen_record_analysis_changed, it)
                } ?: message(R.string.screen_record_analysis_no_change)
                mutableState.update { it.copy(message = result) }
            }
        }
    }

    fun exportSelected(uri: Uri) {
        val selected = mutableState.value.selected ?: return
        viewModelScope.launch {
            runOperation {
                val file = repository.managedVideoFile(selected)
                    ?: throw UiMessageException(message(R.string.screen_record_error_file_missing))
                withContext(Dispatchers.IO) {
                    application.contentResolver.openOutputStream(uri)?.use { output ->
                        file.inputStream().use { it.copyTo(output) }
                    } ?: throw UiMessageException(message(R.string.screen_record_error_export_open))
                }
                mutableState.update { it.copy(message = message(R.string.screen_record_export_success)) }
            }
        }
    }

    fun uploadSelected() {
        val selected = mutableState.value.selected ?: return
        viewModelScope.launch {
            runOperation {
                val result = uploader.upload(selected.id)
                mutableState.update {
                    it.copy(message = message(R.string.screen_record_upload_success, result.statusCode))
                }
            }
        }
    }

    fun deleteSelected() {
        val selected = mutableState.value.selected ?: return
        viewModelScope.launch {
            runOperation {
                repository.delete(selected.id)
                mutableState.update { it.copy(message = message(R.string.screen_record_deleted)) }
            }
        }
    }

    fun clearFeedback() = mutableState.update { it.copy(error = null, message = null) }

    private suspend fun runOperation(block: suspend () -> Unit) {
        mutableState.update { it.copy(isBusy = true, error = null, message = null) }
        try {
            block()
        } catch (error: Exception) {
            mutableState.update {
                it.copy(
                    error = when (error) {
                        is UiMessageException -> error.uiMessage
                        else -> error.message?.let(UiMessage::Plain)
                            ?: message(R.string.screen_record_operation_failed)
                    }
                )
            }
        } finally {
            mutableState.update { it.copy(isBusy = false) }
        }
    }

    private fun ScreenRecordingStatus.isActive(): Boolean =
        this == ScreenRecordingStatus.PENDING_PERMISSION || this == ScreenRecordingStatus.STARTING || this == ScreenRecordingStatus.RECORDING

    private fun message(resourceId: Int, vararg args: Any): UiMessage =
        UiMessage.Resource(resourceId, args.toList())

    private class UiMessageException(val uiMessage: UiMessage) : Exception()
}
