package com.alipay.pi.ui.performance

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.R
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.db.PerformanceResponseEventEntity
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.testing.PerformanceSessionService
import com.alipay.pi.testing.PerformanceMetrics
import com.alipay.pi.testing.PerformancePreviewPhase
import com.alipay.pi.testing.PerformancePreviewState
import com.alipay.pi.testing.PerformancePreviewStatus
import com.alipay.pi.testing.PerformanceSessionUploader
import com.alipay.pi.testing.PerformanceStressConfig
import com.alipay.pi.testing.PerformanceStressController
import com.alipay.pi.testing.PerformanceStressService
import com.alipay.pi.testing.PerformanceStressState
import com.alipay.pi.testing.NetworkRestrictionController
import com.alipay.pi.testing.NetworkRestrictionService
import com.alipay.pi.testing.NetworkRestrictionState
import com.alipay.pi.testing.DirectRecordingCoordinator
import com.alipay.pi.testing.RecordingTarget
import com.alipay.pi.ui.UiMessage
import com.alipay.pi.ui.setup.PermissionSetupNavigator
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun networkRestorationConfirmed(current: NetworkRestrictionState, previous: NetworkRestrictionState,
                                         startUnconfirmed: Boolean, requestedAt: Long): Boolean =
    !current.active && !current.restorePending && current.verificationStatus == "verified_restored" &&
        (!startUnconfirmed || (current != previous && (current.stoppedAtMs ?: 0L) >= requestedAt))

internal fun networkErrorMessage(error: String): UiMessage = UiMessage.Resource(when {
    error.contains("Local ADB is not connected") -> R.string.perf_network_adb_unavailable
    error.contains("No enabled Wi-Fi or mobile-data transport") -> R.string.perf_network_no_active_transport
    error.contains("Network transport state could not be determined") -> R.string.perf_network_state_unknown
    else -> R.string.perf_network_start_failed
}, emptyList())

@HiltViewModel
class PerformanceViewModel @Inject constructor(
    private val repository: PerformanceSessionRepository,
    private val uploader: PerformanceSessionUploader,
    private val stressController: PerformanceStressController,
    private val previewStatus: PerformancePreviewStatus,
    private val networkController: NetworkRestrictionController,
    private val recording: DirectRecordingCoordinator,
    private val application: Application,
    private val permissionSetup: PermissionSetupNavigator,
) : ViewModel() {

    data class State(
        val sessionName: String = "",
        val targetPackage: String = "",
        val targetApps: List<RecordingTarget> = emptyList(),
        val targetAppsLoading: Boolean = false,
        val targetAppsFailed: Boolean = false,
        val sampleIntervalMs: Long = 3_000L,
        val selectedItems: Set<String> = PerformanceMetrics.all.toSet(),
        val showOverlay: Boolean = false,
        val sessions: List<PerformanceSessionEntity> = emptyList(),
        val selectedSessionId: String? = null,
        val snapshots: List<PerformanceSnapshot> = emptyList(),
        val responseEvents: List<PerformanceResponseEventEntity> = emptyList(),
        val resetEvents: List<com.alipay.pi.data.db.PerformanceResetEventEntity> = emptyList(),
        val isCollecting: Boolean = false,
        val preview: PerformancePreviewState? = null,
        val isBusy: Boolean = false,
        val error: UiMessage? = null,
        val message: UiMessage? = null,
        val stressCpuPercent: Int = 0,
        val stressCpuWorkers: Int = 1,
        val stressMemoryMb: Int = 0,
        val stressDurationSeconds: Int = 300,
        val stress: PerformanceStressState,
        val isStressBusy: Boolean = false,
        val stressError: UiMessage? = null,
        val stressMessage: UiMessage? = null,
        val network: NetworkRestrictionState = NetworkRestrictionState(),
        val networkDurationSeconds: Int = 60,
        val networkBusy: Boolean = false,
        val networkUnconfirmed: Boolean = false,
        val networkMessage: UiMessage? = null
    ) {
        val selectedSession: PerformanceSessionEntity?
            get() = sessions.firstOrNull { it.id == selectedSessionId }

        val runningSession: PerformanceSessionEntity?
            get() = sessions.firstOrNull { it.status == PerformanceSessionStatus.RUNNING }

        val performanceActive: Boolean get() = isCollecting || preview?.active == true
        val formEnabled: Boolean get() = !performanceActive && !isBusy
        val deviceScope: Boolean get() = targetPackage == PerformanceMetrics.DEVICE_TARGET
        val metricOptions: List<String> get() = PerformanceMetrics.availableFor(targetPackage)
        val selectedMetrics: Set<String> get() = selectedItems.intersect(metricOptions)

        val latestSnapshot: PerformanceSnapshot?
            get() = snapshots.lastOrNull()

        internal fun withSelection(id: String?): State = if (selectedSessionId == id) this else copy(
            selectedSessionId = id,
            snapshots = emptyList(),
            responseEvents = emptyList(),
            resetEvents = emptyList()
        )

        internal fun withSessions(updated: List<PerformanceSessionEntity>): State {
            val running = updated.firstOrNull { it.status == PerformanceSessionStatus.RUNNING }
            val selection = running?.id?.takeIf { it != runningSession?.id }
                ?: selectedSessionId?.takeIf { id -> updated.any { it.id == id } }
                ?: running?.id ?: updated.firstOrNull()?.id
            return withSelection(selection).copy(sessions = updated, isCollecting = running != null)
        }
    }

    private val _state = MutableStateFlow(State(stress = stressController.state.value))
    val state: StateFlow<State> = _state.asStateFlow()

    private var selectedDataJob: Job? = null
    private var observedSessionId: String? = null
    private var detailsObserved = false
    private var targetAppsJob: Job? = null

    fun loadTargetApps() {
        if (targetAppsJob?.isActive == true) return
        targetAppsJob = viewModelScope.launch {
            _state.update { it.copy(targetAppsLoading = true, targetAppsFailed = false) }
            try {
                val targets = withContext(Dispatchers.IO) { recording.availableTargets() }
                _state.update { it.copy(targetApps = targets) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(targetAppsFailed = true) }
            } finally {
                _state.update { it.copy(targetAppsLoading = false) }
            }
        }
    }

    init {
        viewModelScope.launch {
            previewStatus.state.collect { preview ->
                _state.update { it.copy(preview = preview, error = preview?.error?.let { id -> message(id) } ?: it.error) }
            }
        }
        viewModelScope.launch {
            _state.subscriptionCount.map { it > 0 }.distinctUntilChanged().collect { active ->
                detailsObserved = active
                if (active) observeSnapshots(_state.value.selectedSessionId)
                else {
                    selectedDataJob?.cancel()
                    selectedDataJob = null
                    observedSessionId = null
                    _state.update { it.copy(snapshots = emptyList(), responseEvents = emptyList()) }
                }
            }
        }
        viewModelScope.launch {
            repository.recoverInterruptedOnStartup()
            repository.observeSessions().collect { sessions ->
                val updated = _state.updateAndGet { it.withSessions(sessions) }
                observeSnapshots(updated.selectedSessionId)
            }
        }
        viewModelScope.launch {
            stressController.state.collect { stress ->
                _state.update { it.copy(stress = stress) }
            }
        }
        viewModelScope.launch {
            networkController.state.collect { network -> _state.update { state ->
                val finished = state.network.active && !network.active
                val verified = !network.restorePending && network.verificationStatus == "verified_restored"
                state.copy(network = network,
                    networkUnconfirmed = if (finished && verified) false else state.networkUnconfirmed,
                    networkMessage = if (finished) message(if (verified) R.string.perf_network_restored else R.string.perf_network_restore_pending)
                        else state.networkMessage)
            } }
        }
    }

    fun setSessionName(name: String) {
        _state.update { it.copy(sessionName = name) }
    }

    fun setTargetPackage(pkg: String) {
        _state.update { if (!it.formEnabled) it else it.copy(targetPackage = pkg) }
    }

    fun setInterval(ms: Long) {
        _state.update { it.copy(sampleIntervalMs = ms.coerceIn(1_000L, 30_000L)) }
    }

    fun setMetric(item: String, enabled: Boolean) {
        if (item !in PerformanceMetrics.all) return
        _state.update { state ->
            val items = if (enabled) state.selectedItems + item else state.selectedItems - item
            state.copy(selectedItems = items)
        }
    }

    fun setShowOverlay(enabled: Boolean) {
        _state.update { it.copy(showOverlay = enabled) }
    }

    fun selectSession(id: String) {
        if (_state.value.sessions.none { it.id == id }) return
        _state.update { it.withSelection(id).copy(error = null, message = null) }
        observeSnapshots(id)
    }

    fun startCollection() {
        val snapshot = _state.value
        val pkg = snapshot.targetPackage.trim()
        if (!snapshot.deviceScope && !PACKAGE_NAME.matches(pkg)) {
            _state.update { it.copy(error = message(R.string.perf_error_invalid_target), message = null) }
            return
        }
        if (!snapshot.formEnabled || previewStatus.state.value?.active == true) return
        if (snapshot.selectedMetrics.isEmpty()) {
            _state.update { it.copy(error = message(R.string.perf_select_metric)) }
            return
        }
        if (snapshot.showOverlay && !checkOverlayPermission()) return

        val sessionId = UUID.randomUUID().toString()
        val name = snapshot.sessionName.trim().ifBlank { targetLabel(pkg) }
        _state.update { it.copy(isBusy = true, error = null, message = null) }
        viewModelScope.launch {
            try {
                PerformanceSessionService.start(
                    application,
                    sessionId,
                    name,
                    pkg,
                    snapshot.sampleIntervalMs,
                    snapshot.selectedMetrics,
                    snapshot.showOverlay
                )
                val created = awaitSession(sessionId)
                when {
                    created == null -> _state.update { it.copy(error = message(R.string.perf_error_start_timeout)) }
                    created.status != PerformanceSessionStatus.RUNNING -> {
                        _state.update {
                            it.copy(
                                error = created.errorMsg?.let(UiMessage::Plain)
                                    ?: message(R.string.perf_error_start_failed_detail, created.status)
                            )
                        }
                    }
                    else -> selectSession(sessionId)
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(error = message(R.string.perf_error_start_failed_detail, e.message.orEmpty()))
                }
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    fun startPreview() {
        val form = _state.value
        if (!form.formEnabled || previewStatus.state.value?.active == true) return
        val target = form.targetPackage.trim()
        val launch = if (PACKAGE_NAME.matches(target)) application.packageManager.getLaunchIntentForPackage(target) else null
        val error = when {
            !form.deviceScope && launch == null -> R.string.perf_error_invalid_target
            form.selectedMetrics.isEmpty() -> R.string.perf_select_metric
            else -> null
        }
        if (error != null) {
            _state.update { it.copy(error = message(error), message = null) }
            return
        }
        if (!checkOverlayPermission()) return
        val id = UUID.randomUUID().toString()
        _state.update { it.copy(isBusy = true, error = null, message = null) }
        viewModelScope.launch {
            var started = false
            var observing = false
            try {
                PerformanceSessionService.startPreview(application, id, form.sessionName.trim().ifBlank { targetLabel(target) },
                    target, form.sampleIntervalMs, form.selectedMetrics)
                started = true
                val result = withTimeoutOrNull(12_000L) {
                    previewStatus.state.first {
                        it != null && ((it.id == id && it.phase != PerformancePreviewPhase.STARTING) ||
                            (it.id != id && it.active))
                    }
                }
                if (result?.id == id && result.phase == PerformancePreviewPhase.OBSERVING) {
                    launch?.let { application.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    observing = true
                } else {
                    val reason = when {
                        result == null -> R.string.perf_error_start_timeout
                        result.id != id -> R.string.perf_live_busy
                        else -> result.error ?: R.string.perf_preview_failed
                    }
                    _state.update { it.copy(error = message(reason)) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = message(R.string.perf_preview_failed)) }
            } finally {
                if (started && !observing) runCatching { PerformanceSessionService.endPreview(application, id) }
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    private fun targetLabel(target: String): String =
        if (target == PerformanceMetrics.DEVICE_TARGET) application.getString(R.string.perf_device_target) else target

    fun beginPreviewRecording() = controlPreview(PerformanceSessionService::beginPreviewRecording)
    fun endPreview() = controlPreview(PerformanceSessionService::endPreview)

    private fun controlPreview(command: (Application, String) -> Unit) {
        val preview = _state.value.preview?.takeIf { it.phase == PerformancePreviewPhase.OBSERVING } ?: return
        try {
            command(application, preview.id)
        } catch (_: Exception) {
            _state.update { it.copy(error = message(R.string.perf_preview_failed)) }
        }
    }

    fun showRunningOverlay() {
        val preview = _state.value.preview?.takeIf { it.active }
        val running = _state.value.runningSession
        if (preview == null && running == null) return
        if (_state.value.isBusy) return
        if (!checkOverlayPermission()) return
        try {
            if (preview != null) PerformanceSessionService.showPreview(application, preview.id)
            else PerformanceSessionService.showOverlay(application, requireNotNull(running).id)
        }
        catch (e: Exception) { _state.update { it.copy(error = message(R.string.perf_overlay_show_failed)) } }
    }

    private fun checkOverlayPermission(): Boolean {
        val permission = CapabilityPermission.OVERLAY
        if (!permissionSetup.needsPermission(permission)) return true
        _state.update { it.copy(error = message(R.string.perf_overlay_permission_required), message = null) }
        permissionSetup.openMissing(permission)
        return false
    }

    fun stopCollection() {
        val state = _state.value
        val sessionId = if (state.preview?.active == true) {
            state.preview.takeIf { it.phase == PerformancePreviewPhase.RECORDING }?.sessionId
        } else state.runningSession?.id
        if (sessionId == null) return
        if (_state.value.isBusy) return
        _state.update { it.copy(isBusy = true, error = null, message = null) }
        viewModelScope.launch {
            try {
                PerformanceSessionService.stop(application, sessionId)
                val stopped = awaitTerminalSession(sessionId)
                if (stopped == null || stopped.status == PerformanceSessionStatus.RUNNING) {
                    _state.update { it.copy(error = message(R.string.perf_error_stop_timeout)) }
                } else if (stopped.status == PerformanceSessionStatus.COMPLETED) {
                    _state.update { it.copy(message = message(R.string.perf_collection_stopped)) }
                } else {
                    _state.update { it.copy(error = message(R.string.perf_error_stop_failed, stopped.errorMsg ?: stopped.status)) }
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(error = message(R.string.perf_error_stop_failed, e.message.orEmpty()))
                }
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    fun deleteSelectedSession() {
        val session = _state.value.selectedSession ?: return
        if (session.status == PerformanceSessionStatus.RUNNING || _state.value.isBusy) return
        _state.update { it.copy(isBusy = true, error = null, message = null) }
        viewModelScope.launch {
            try {
                repository.deleteSession(session.id)
                _state.update { it.copy(message = message(R.string.perf_session_deleted)) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(error = message(R.string.perf_error_delete_failed, e.message.orEmpty()))
                }
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    fun exportSelectedSession(uri: Uri, csvZip: Boolean = false) {
        val session = _state.value.selectedSession ?: return
        if (_state.value.isBusy) return
        _state.update { it.copy(isBusy = true, error = null, message = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    application.contentResolver.openOutputStream(uri, "w")?.use { stream ->
                        if (csvZip) {
                            if (!repository.exportSessionCsvZip(session.id, stream)) {
                                error(application.getString(R.string.perf_error_session_missing))
                            }
                        } else {
                            val json = repository.exportSessionJson(session.id)
                                ?: error(application.getString(R.string.perf_error_session_missing))
                            stream.writer(Charsets.UTF_8).use { it.write(json) }
                        }
                    } ?: error(application.getString(R.string.perf_error_export_open))
                }
                _state.update { it.copy(message = message(R.string.perf_export_success)) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(error = message(R.string.perf_error_export_failed, e.message.orEmpty()))
                }
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    fun uploadSelectedSession() {
        val session = _state.value.selectedSession ?: return
        if (session.status == PerformanceSessionStatus.RUNNING || _state.value.isBusy) return
        _state.update { it.copy(isBusy = true, error = null, message = null) }
        viewModelScope.launch {
            try {
                val result = uploader.upload(session.id)
                _state.update {
                    it.copy(message = message(R.string.perf_upload_success, result.statusCode))
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(error = message(R.string.perf_error_upload_failed, e.message.orEmpty()))
                }
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    fun suggestedExportName(csvZip: Boolean = false): String {
        val session = _state.value.selectedSession
        val base = session?.name.orEmpty().ifBlank { "performance-session" }
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
            .trim('-')
            .ifBlank { "performance-session" }
        return if (csvZip) "$base-csv.zip" else "$base.json"
    }

    fun clearNotice() {
        _state.update { it.copy(error = null, message = null) }
    }

    fun setStressCpuPercent(percent: Int) {
        _state.update {
            it.copy(stressCpuPercent = percent.coerceIn(0, 100), stressError = null, stressMessage = null)
        }
    }

    fun setStressCpuWorkers(workers: Int) {
        _state.update {
            it.copy(
                stressCpuWorkers = workers.coerceIn(1, it.stress.limits.maxCpuWorkers),
                stressError = null,
                stressMessage = null
            )
        }
    }

    fun setStressMemoryMb(memoryMb: Int) {
        _state.update {
            it.copy(
                stressMemoryMb = memoryMb.coerceIn(0, it.stress.limits.maxMemoryMb),
                stressError = null,
                stressMessage = null
            )
        }
    }

    fun setStressDurationSeconds(seconds: Int) {
        _state.update {
            it.copy(
                stressDurationSeconds = seconds.coerceIn(1, it.stress.limits.maxDurationSeconds),
                stressError = null,
                stressMessage = null
            )
        }
    }

    fun startStress() {
        val snapshot = _state.value
        if (snapshot.isStressBusy) return
        val config = PerformanceStressConfig(
            cpuPercent = snapshot.stressCpuPercent,
            cpuWorkers = if (snapshot.stressCpuPercent > 0) snapshot.stressCpuWorkers else 0,
            memoryMb = snapshot.stressMemoryMb,
            durationSeconds = snapshot.stressDurationSeconds
        )
        stressController.validate(config)?.let { error ->
            _state.update { it.copy(stressError = stressErrorLabel(error), stressMessage = null) }
            return
        }

        val requestedAt = System.currentTimeMillis()
        _state.update { it.copy(isStressBusy = true, stressError = null, stressMessage = null) }
        viewModelScope.launch {
            try {
                PerformanceStressService.start(application, config, adjustable = true)
                val started = awaitStressStart(config, requestedAt)
                when {
                    started == null -> _state.update {
                        it.copy(stressError = message(R.string.perf_stress_start_timeout))
                    }
                    !started.active -> _state.update {
                        it.copy(
                            stressError = started.error?.let(UiMessage::Plain)
                                ?: message(R.string.perf_stress_start_failed)
                        )
                    }
                    else -> _state.update { it.copy(stressMessage = message(R.string.perf_stress_started)) }
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        stressError = message(R.string.perf_stress_start_failed_detail, e.message.orEmpty())
                    )
                }
            } finally {
                _state.update { it.copy(isStressBusy = false) }
            }
        }
    }

    fun stopStress() {
        if (!_state.value.stress.active || _state.value.isStressBusy) return
        _state.update { it.copy(isStressBusy = true, stressError = null, stressMessage = null) }
        viewModelScope.launch {
            try {
                PerformanceStressService.stop(application)
                val stopped = awaitStressStop()
                if (stopped == null) {
                    _state.update { it.copy(stressError = message(R.string.perf_stress_stop_timeout)) }
                } else {
                    _state.update { it.copy(stressMessage = message(R.string.perf_stress_stopped)) }
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(stressError = message(R.string.perf_stress_stop_failed, e.message.orEmpty()))
                }
            } finally {
                _state.update { it.copy(isStressBusy = false) }
            }
        }
    }

    fun setNetworkDuration(seconds: Int) {
        _state.update { it.copy(networkDurationSeconds = seconds.coerceIn(1, NetworkRestrictionController.MAX_DURATION_SECONDS)) }
    }

    fun startNetworkRestriction() {
        val state = _state.value
        val target = state.targetPackage.trim()
        if (state.networkBusy || state.networkUnconfirmed || state.network.active || state.network.restorePending) return
        if (!PACKAGE_NAME.matches(target) || runCatching { application.packageManager.getApplicationInfo(target, 0) }.isFailure) {
            _state.update { it.copy(networkMessage = message(R.string.perf_network_target_invalid)) }
            return
        }
        val permission = CapabilityPermission.LOCAL_ADB
        if (permissionSetup.needsPermission(permission)) {
            _state.update { it.copy(networkMessage = message(R.string.perf_network_adb_unavailable)) }
            permissionSetup.openMissing(permission)
            return
        }
        val requestedAt = System.currentTimeMillis()
        _state.update { it.copy(networkBusy = true, networkMessage = null) }
        viewModelScope.launch {
            try {
                NetworkRestrictionService.start(application, target, state.networkDurationSeconds)
                val result = kotlinx.coroutines.withTimeoutOrNull(12_000) {
                    networkController.state.first { current ->
                        current != state.network && current.targetPackage == target && ((current.startedAtMs ?: 0L) >= requestedAt ||
                            (current.stopReason == "start_failed" && (current.stoppedAtMs ?: 0L) >= requestedAt))
                    }
                }
                _state.update { it.copy(networkUnconfirmed = result == null, networkMessage = when {
                    result?.active == true -> if (networkController.state.value.active) message(R.string.perf_network_started) else it.networkMessage
                    result?.error != null -> networkErrorMessage(requireNotNull(result.error))
                    else -> message(R.string.perf_network_start_timeout)
                }) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { _state.update { it.copy(networkMessage = message(R.string.perf_network_start_failed)) } }
            finally { _state.update { it.copy(networkBusy = false) } }
        }
    }

    fun stopNetworkRestriction() {
        val state = _state.value
        if (state.networkBusy || (!state.networkUnconfirmed && !state.network.active && !state.network.restorePending)) return
        val requestedAt = System.currentTimeMillis()
        _state.update { it.copy(networkBusy = true, networkMessage = null) }
        viewModelScope.launch {
            try {
                NetworkRestrictionService.stop(application)
                val restored = kotlinx.coroutines.withTimeoutOrNull(30_000) {
                    networkController.state.first { networkRestorationConfirmed(it, state.network, state.networkUnconfirmed, requestedAt) }
                } != null
                _state.update { it.copy(networkUnconfirmed = !restored, networkMessage = message(if (restored) R.string.perf_network_restored else R.string.perf_network_restore_pending)) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { _state.update { it.copy(networkMessage = message(R.string.perf_network_restore_pending)) } }
            finally { _state.update { it.copy(networkBusy = false) } }
        }
    }

    private fun observeSnapshots(sessionId: String?) {
        if (!detailsObserved) return
        if (selectedDataJob?.isActive == true && observedSessionId == sessionId) return
        selectedDataJob?.cancel()
        observedSessionId = sessionId
        if (sessionId == null) {
            _state.update { it.copy(snapshots = emptyList(), responseEvents = emptyList(), resetEvents = emptyList()) }
            return
        }
        selectedDataJob = viewModelScope.launch {
            combine(
                repository.observeSnapshots(sessionId),
                repository.observeResponseEvents(sessionId),
                repository.observeResetEvents(sessionId)
            ) { snapshots, responseEvents, resetEvents -> Triple(snapshots, responseEvents, resetEvents) }
                .collect { (snapshots, responseEvents, resetEvents) ->
                _state.update {
                    if (it.selectedSessionId == sessionId) it.copy(snapshots = snapshots, responseEvents = responseEvents, resetEvents = resetEvents)
                    else it
                }
            }
        }
    }

    private suspend fun awaitSession(id: String): PerformanceSessionEntity? {
        repeat(40) {
            repository.getSession(id)?.let { return it }
            delay(100L)
        }
        return null
    }

    private suspend fun awaitTerminalSession(id: String): PerformanceSessionEntity? {
        repeat(50) {
            repository.getSession(id)?.let { session ->
                if (session.status != PerformanceSessionStatus.RUNNING) return session
            }
            delay(100L)
        }
        return repository.getSession(id)
    }

    private suspend fun awaitStressStart(
        config: PerformanceStressConfig,
        requestedAt: Long
    ): PerformanceStressState? {
        repeat(100) {
            stressController.state.value.let { state ->
                if (state.config == config && (state.startedAtMs ?: 0L) >= requestedAt) return state
                if (state.config == config && state.error != null) return state
            }
            delay(100L)
        }
        return null
    }

    private suspend fun awaitStressStop(): PerformanceStressState? {
        repeat(50) {
            stressController.state.value.let { if (!it.active) return it }
            delay(100L)
        }
        return stressController.state.value.takeUnless { it.active }
    }

    private fun stressErrorLabel(error: String): UiMessage = when {
        error.contains("at least one") -> message(R.string.perf_stress_enable_one)
        error.contains("cpu_workers") -> message(R.string.perf_stress_cpu_limit)
        error.contains("memory_mb") -> message(R.string.perf_stress_memory_limit)
        error.contains("duration_seconds") -> message(R.string.perf_stress_duration_limit)
        else -> UiMessage.Plain(error)
    }

    private fun message(resourceId: Int, vararg args: Any): UiMessage =
        UiMessage.Resource(resourceId, args.toList())

    private companion object {
        val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
