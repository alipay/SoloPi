package com.alipay.pi.ui.test

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.alipay.pi.R
import com.alipay.pi.a2a.A2ARegistry
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.data.db.TestReportEntity
import com.alipay.pi.data.db.TestRunEntity
import com.alipay.pi.data.model.TestAssertion
import com.alipay.pi.data.model.TestCaseParameterConfig
import com.alipay.pi.data.model.TestRun
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.skill.ReplayPermissionRequirement
import com.alipay.pi.testing.DirectRecordingCoordinator
import com.alipay.pi.testing.RecordingStartResult
import com.alipay.pi.testing.RecordingTarget
import com.alipay.pi.testing.TestExecutionEngine
import com.alipay.pi.testing.ReplayOptions
import com.alipay.pi.ui.UiMessage
import com.alipay.pi.ui.setup.PermissionSetupNavigator
import com.google.gson.JsonObject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

@HiltViewModel
class TestViewModel @Inject constructor(
    internal val testRepository: TestRepository,
    private val executionEngine: TestExecutionEngine,
    private val a2aRegistry: A2ARegistry,
    private val directRecordingCoordinator: DirectRecordingCoordinator,
    private val soloPiSettingsRepository: SoloPiSettingsRepository,
    private val permissionSetup: PermissionSetupNavigator,
) : ViewModel() {

    val directRecordingState = directRecordingCoordinator.state
    val automationFloatingControls = soloPiSettingsRepository.settingsFlow
        .map { it.automationFloatingControls }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    suspend fun restartAppBeforeReplay(): Boolean = soloPiSettingsRepository.settingsFlow.first().restartAppOnPlay
    val allowReplayDifferentApp = soloPiSettingsRepository.settingsFlow
        .map { it.allowReplayDifferentApp }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Test cases, newest first. */
    val cases: StateFlow<List<com.alipay.pi.data.db.TestCaseSummary>> = testRepository.observeCaseSummaries()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** All test runs (压测/合并报告聚合层), newest first. */
    val runs: StateFlow<List<TestRunEntity>> = testRepository.observeAllRuns()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** All test reports, newest first. */
    val reports: StateFlow<List<TestReportEntity>> = testRepository.observeAllReports()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _runningCaseId = MutableStateFlow<String?>(null)
    val runningCaseId: StateFlow<String?> = _runningCaseId.asStateFlow()

    private val _runningRunId = MutableStateFlow<String?>(null)
    val runningRunId: StateFlow<String?> = _runningRunId.asStateFlow()

    private val _lastReportId = MutableStateFlow<String?>(null)
    val lastReportId: StateFlow<String?> = _lastReportId.asStateFlow()

    private val _lastRunId = MutableStateFlow<String?>(null)
    val lastRunId: StateFlow<String?> = _lastRunId.asStateFlow()

    private val _toast = MutableStateFlow<UiMessage?>(null)
    val toast: StateFlow<UiMessage?> = _toast.asStateFlow()

    fun consumeToast() { _toast.value = null }

    fun cancelReplay() {
        if (executionEngine.cancelReplay()) showMessage(R.string.test_case_cancel_requested)
    }

    fun refreshReplayNotification() = executionEngine.refreshReplayNotification()

    fun showMessage(message: String) { _toast.value = UiMessage.Plain(message) }

    private fun showMessage(resourceId: Int, vararg args: Any) {
        _toast.value = UiMessage.Resource(resourceId, args.toList())
    }

    private val _recordingTargets = MutableStateFlow<List<RecordingTarget>>(emptyList())
    val recordingTargets: StateFlow<List<RecordingTarget>> = _recordingTargets.asStateFlow()
    private val _recordingTargetsLoading = MutableStateFlow(true)
    val recordingTargetsLoading: StateFlow<Boolean> = _recordingTargetsLoading.asStateFlow()
    private val _recordingTargetsLoadFailed = MutableStateFlow(false)
    val recordingTargetsLoadFailed: StateFlow<Boolean> = _recordingTargetsLoadFailed.asStateFlow()
    private var recordingTargetsJob: Job? = null
    private var savingDirectRecording = false
    val lastRecordingTarget: String? get() = directRecordingCoordinator.lastTargetPackage()
    private val _startingRecording = MutableStateFlow(false)
    val startingRecording: StateFlow<Boolean> = _startingRecording.asStateFlow()

    fun loadRecordingTargets() {
        if (recordingTargetsJob?.isActive == true) return
        _recordingTargetsLoading.value = true
        _recordingTargetsLoadFailed.value = false
        recordingTargetsJob = viewModelScope.launch {
            try {
                _recordingTargets.value = withContext(Dispatchers.IO) {
                    directRecordingCoordinator.availableTargets()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _recordingTargetsLoadFailed.value = true
                showMessage(R.string.record_target_load_failed)
            } finally {
                _recordingTargetsLoading.value = false
            }
        }
    }

    fun startDirectRecording(targetPackage: String, name: String, rawTouchMode: Boolean, rawMultiTouchMode: Boolean = false, onStarted: () -> Unit) {
        if (_runningCaseId.value != null || _runningRunId.value != null) {
            showMessage(R.string.test_case_record_blocked_by_run)
            return
        }
        if (directRecordingState.value.hasDraft || directRecordingState.value.isRecording) {
            showMessage(R.string.record_target_draft_exists)
            return
        }
        if (_startingRecording.value) return
        if (!AccessibilityCoreService.isRunning()) {
            if (permissionSetup.needsPermission(CapabilityPermission.ACCESSIBILITY)) {
                showPermissionRequirement(CapabilityPermission.ACCESSIBILITY)
            } else showMessage(R.string.test_case_record_accessibility_required)
            return
        }
        _startingRecording.value = true
        viewModelScope.launch {
            try {
                when (directRecordingCoordinator.startTarget(targetPackage, name.trim(), null, rawTouchMode, rawMultiTouchMode = rawMultiTouchMode)) {
                    RecordingStartResult.STARTED -> {
                        showMessage(R.string.test_case_record_started)
                        onStarted()
                    }
                    RecordingStartResult.BUSY -> showMessage(R.string.test_case_record_blocked_by_run)
                    RecordingStartResult.TARGET_UNAVAILABLE -> showMessage(R.string.record_target_unavailable)
                    RecordingStartResult.LAUNCH_FAILED -> showMessage(R.string.record_target_launch_failed)
                    RecordingStartResult.LAUNCH_UNCONFIRMED -> showMessage(R.string.record_target_launch_unconfirmed)
                    RecordingStartResult.LOCAL_ADB_REQUIRED -> showPermissionRequirement(CapabilityPermission.LOCAL_ADB)
                    RecordingStartResult.RAW_UNAVAILABLE -> showMessage(R.string.record_raw_unavailable)
                    RecordingStartResult.MULTI_TOUCH_UNAVAILABLE -> showMessage(R.string.record_multi_unavailable)
                    RecordingStartResult.FLOATING_RAW_CONFLICT -> showMessage(R.string.record_floating_raw_conflict)
                }
            } finally {
                _startingRecording.value = false
            }
        }
    }

    fun stopDirectRecording() {
        val recordingId = directRecordingCoordinator.state.value.recordingId
        viewModelScope.launch {
            directRecordingCoordinator.stopAndAwait(recordingId)
            val draft = directRecordingCoordinator.state.value
            if (draft.recordingId != recordingId || draft.isRecording) return@launch
            val count = draft.steps.size
            if (count > 0) {
                showMessage(R.string.test_case_record_stopped, count)
            } else {
                showMessage(R.string.test_case_record_no_actions)
            }
        }
    }

    fun discardDirectRecording() {
        val expected = directRecordingCoordinator.state.value
        viewModelScope.launch {
            if (directRecordingCoordinator.discardAndAwait(expected)) {
                showMessage(R.string.test_case_record_draft_discarded)
            } else {
                showMessage(R.string.record_draft_changed)
            }
        }
    }

    fun removeDraftStep(stepId: String) {
        directRecordingCoordinator.removeStep(stepId)
    }

    fun moveDraftStep(stepId: String, delta: Int) {
        directRecordingCoordinator.moveStep(stepId, delta)
    }

    fun addDraftScroll(direction: String) {
        directRecordingCoordinator.addDraftScroll(direction)
    }

    fun saveDirectRecording(name: String, intent: String) {
        if (savingDirectRecording) return
        val draft = directRecordingCoordinator.state.value
        if (draft.isRecording) {
            showMessage(R.string.test_case_record_stop_first)
            return
        }
        if (draft.steps.isEmpty()) {
            showMessage(R.string.test_case_record_draft_empty)
            return
        }
        savingDirectRecording = true
        viewModelScope.launch {
            try {
                testRepository.saveCase(
                    name = name.trim().ifBlank { "SoloPi-AI ${System.currentTimeMillis()}" },
                    intent = intent.trim(),
                    steps = draft.steps,
                    targetPackage = draft.targetPackage,
                    source = com.alipay.pi.data.model.TestCaseSource.RECORDED
                )
                directRecordingCoordinator.discardIfUnchanged(draft)
                showMessage(R.string.test_case_record_saved)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showMessage(R.string.test_case_record_save_failed)
            } finally {
                savingDirectRecording = false
            }
        }
    }

    /** Replay a saved case once; updates lastReportId when finished. */
    fun runCase(caseId: String, targetPackage: String? = null) {
        if (_runningCaseId.value != null || _runningRunId.value != null) {
            showMessage(R.string.test_case_run_busy)
            return
        }
        viewModelScope.launch {
            _runningCaseId.value = caseId
            val requirement = ReplayPermissionRequirement()
            try {
                val reportId = withContext(requirement) {
                    executionEngine.replay(caseId, ReplayOptions(targetPackageOverride = targetPackage))
                }
                _lastReportId.value = reportId
                // Check if the report was actually created (vs. a runId fallback)
                val report = testRepository.getReport(reportId)
                val runId = report?.runId
                val reportCount = runId?.let { testRepository.getReportsByRun(it).size } ?: 0
                if (runId != null) _lastRunId.value = runId
                _toast.value = when {
                    report == null -> UiMessage.Resource(R.string.test_case_run_no_report)
                    reportCount > 1 -> UiMessage.Resource(
                        R.string.test_case_run_parameterized_reports,
                        listOf(reportCount)
                    )
                    else -> UiMessage.Resource(R.string.test_case_run_complete)
                }
                requirement.permission?.let(::showPermissionRequirement)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(R.string.test_case_run_failed, e.message.orEmpty())
            } finally {
                _runningCaseId.value = null
            }
        }
    }

    /**
     * Run a stress-test / merged-report plan: each case runs [iterationsPerCase] times, all
     * aggregated into ONE TestRun. Updates [lastRunId] when finished. Used by the multi-select
     * "运行(合并报告)" and "压测(N次)" UI entries.
     */
    fun runCases(
        caseIds: List<String>,
        iterationsPerCase: Int,
        runName: String?,
        parameterSets: List<Map<String, String>> = emptyList()
    ) {
        if (caseIds.isEmpty()) {
            showMessage(R.string.test_case_none_selected)
            return
        }
        if (_runningCaseId.value != null || _runningRunId.value != null) {
            showMessage(R.string.test_case_run_busy)
            return
        }
        viewModelScope.launch {
            _runningRunId.value = "pending"
            val requirement = ReplayPermissionRequirement()
            try {
                val runId = withContext(requirement) {
                    if (parameterSets.isEmpty()) {
                        executionEngine.runCases(caseIds, iterationsPerCase, runName)
                    } else {
                        executionEngine.runCasesParameterized(caseIds, iterationsPerCase, runName, parameterSets)
                    }
                }
                _lastRunId.value = runId
                val n = caseIds.size
                _toast.value = when {
                    parameterSets.isNotEmpty() -> UiMessage.Resource(
                        R.string.test_case_run_parameterized_complete,
                        listOf(n, parameterSets.size, iterationsPerCase)
                    )
                    iterationsPerCase > 1 && n > 1 -> UiMessage.Resource(
                        R.string.test_case_run_stress_multi_complete,
                        listOf(n, iterationsPerCase)
                    )
                    iterationsPerCase > 1 -> UiMessage.Resource(
                        R.string.test_case_run_stress_complete,
                        listOf(iterationsPerCase)
                    )
                    n > 1 -> UiMessage.Resource(
                        R.string.test_case_run_merge_complete,
                        listOf(n)
                    )
                    else -> UiMessage.Resource(R.string.test_case_run_complete)
                }
                requirement.permission?.let(::showPermissionRequirement)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(R.string.test_case_run_failed, e.message.orEmpty())
            } finally {
                _runningRunId.value = null
            }
        }
    }

    private fun showPermissionRequirement(permission: CapabilityPermission) {
        showMessage(permissionSetup.blockedMessage(permission))
        permissionSetup.openMissing(permission)
    }

    fun deleteCase(caseId: String) {
        viewModelScope.launch { testRepository.deleteCase(caseId) }
    }

    fun deleteReport(reportId: String) {
        viewModelScope.launch { testRepository.deleteReport(reportId) }
    }

    fun deleteRun(runId: String) {
        viewModelScope.launch { testRepository.deleteRun(runId) }
    }

    suspend fun getSteps(caseId: String) = testRepository.getSteps(caseId)
    suspend fun getStepResults(reportId: String) = testRepository.getStepResults(reportId)
    suspend fun getReport(reportId: String) = testRepository.getReport(reportId)
    suspend fun getCase(caseId: String) = testRepository.getCase(caseId)
    suspend fun getCaseParameterConfig(caseId: String) = testRepository.getCaseParameterConfig(caseId)
    suspend fun getPerformanceSnapshots(reportId: String) = testRepository.getPerformanceSnapshots(reportId)
    suspend fun getLogcatAnalysis(reportId: String) = testRepository.getLogcatAnalysis(reportId)
    suspend fun getLogcatPath(reportId: String) = testRepository.getLogcatPath(reportId)

    suspend fun getRun(runId: String): TestRun? = testRepository.getRun(runId)
    suspend fun getReportsByRun(runId: String): List<TestReportEntity> = testRepository.getReportsByRun(runId)

    /** Replace a case's full step list. */
    fun updateSteps(
        caseId: String,
        steps: List<TestStep>,
        onSaved: () -> Unit = {}
    ) {
        viewModelScope.launch {
            runCatching { testRepository.updateCase(caseId, steps = steps) }
                .onSuccess {
                    showMessage(R.string.test_case_steps_saved)
                    onSaved()
                }
                .onFailure { showMessage(R.string.test_case_save_failed, it.message.orEmpty()) }
        }
    }

    fun updateCaseMetadata(
        caseId: String,
        name: String,
        intent: String,
        targetPackage: String?,
        onSaved: () -> Unit = {}
    ) {
        viewModelScope.launch {
            runCatching { testRepository.updateCaseMetadata(caseId, name, intent, targetPackage) }
                .onSuccess {
                    showMessage(R.string.test_case_metadata_saved)
                    onSaved()
                }
                .onFailure { showMessage(R.string.test_case_save_failed, it.message.orEmpty()) }
        }
    }

    fun updateCaseParameterConfig(
        caseId: String,
        config: TestCaseParameterConfig,
        onSaved: () -> Unit = {}
    ) {
        viewModelScope.launch {
            runCatching { testRepository.updateCaseParameterConfig(caseId, config) }
                .onSuccess {
                    showMessage(R.string.test_case_parameters_saved)
                    onSaved()
                }
                .onFailure { showMessage(R.string.test_case_save_failed, it.message.orEmpty()) }
        }
    }

    // Retained across configuration changes only; never placed in saved state or storage.
    internal var pendingCaseImportSeed: String? = null
    internal var pendingCaseExportJson: String? = null

    fun importCases(json: String, legacyAesSeed: String) {
        viewModelScope.launch {
            val result = try {
                testRepository.importCasesDetailed(json, legacyAesSeed)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showMessage(R.string.test_case_import_failed, UiMessage.Resource(R.string.test_case_import_storage_failed))
                return@launch
            }
            _toast.value = if (result.isSuccess) {
                val format = if (result.format == TestRepository.ImportCasesResult.FORMAT_LEGACY) {
                    UiMessage.Resource(R.string.test_case_import_format_legacy)
                } else {
                    UiMessage.Resource(R.string.test_case_import_format_current)
                }
                UiMessage.Resource(
                    R.string.test_case_import_success,
                    listOf(result.caseIds.size, format)
                )
            } else {
                UiMessage.Resource(
                    R.string.test_case_import_failed,
                    listOf(result.error.orEmpty())
                )
            }
        }
    }

    suspend fun exportCases(caseIds: List<String>, legacyAesSeed: String = com.alipay.pi.testing.LegacySoloPiCrypto.DEFAULT_SEED): String =
        testRepository.exportCases(caseIds, legacyAesSeed)

    suspend fun exportCasesWithDiagnostics(caseIds: List<String>, legacyAesSeed: String) =
        testRepository.exportCasesWithDiagnostics(caseIds, legacyAesSeed)

    /** Attach a screenshot_judge assertion to a specific step (matched by stepId). */
    fun setScreenshotJudge(caseId: String, stepId: String, expectation: String) {
        viewModelScope.launch {
            val steps = testRepository.getSteps(caseId).map { step ->
                if (step.id == stepId) step.copy(
                    assertion = TestAssertion(
                        type = "screenshot_judge",
                        params = mapOf("expectation" to expectation)
                    )
                ) else step
            }
            testRepository.updateCase(caseId, steps = steps)
            showMessage(R.string.test_case_screenshot_assertion_saved)
        }
    }

    /** Clear the assertion on a step. */
    fun clearAssertion(caseId: String, stepId: String) {
        viewModelScope.launch {
            val steps = testRepository.getSteps(caseId).map { step ->
                if (step.id == stepId) step.copy(assertion = null) else step
            }
            testRepository.updateCase(caseId, steps = steps)
        }
    }

    /** AI summary state for logcat analysis (per-report) */
    private val _logcatSummary = MutableStateFlow<String?>(null)
    val logcatSummary: StateFlow<String?> = _logcatSummary.asStateFlow()

    /** AI summary loading state */
    private val _logcatSummaryLoading = MutableStateFlow(false)
    val logcatSummaryLoading: StateFlow<Boolean> = _logcatSummaryLoading.asStateFlow()

    /**
     * Re-trigger A2A LogcatAnalyzer Agent to summarize logcat for a single report.
     * Also persists the result to DB so it's available on next view.
     */
    fun requestLogcatSummary(reportId: String) {
        viewModelScope.launch {
            _logcatSummaryLoading.value = true
            try {
                val payload = JsonObject().apply { addProperty("reportId", reportId) }
                val result = a2aRegistry.sendTask(
                    A2ARole.LOGCAT_ANALYZER,
                    "ui_client",
                    "analyze_logcat",
                    payload
                )
                val summary = result.data?.get("summary")?.asString
                _logcatSummary.value = summary
                if (summary != null) {
                    testRepository.updateReportLogcatSummary(reportId, summary)
                }
            } catch (_: Exception) {
                _logcatSummary.value = null
            } finally {
                _logcatSummaryLoading.value = false
            }
        }
    }

    /**
     * Re-trigger A2A LogcatAnalyzer Agent to summarize aggregate logcat for a run.
     * Also persists the result to DB so it's available on next view.
     */
    fun requestLogcatSummaryForRun(runId: String) {
        viewModelScope.launch {
            _logcatSummaryLoading.value = true
            try {
                val payload = JsonObject().apply { addProperty("runId", runId) }
                val result = a2aRegistry.sendTask(
                    A2ARole.LOGCAT_ANALYZER,
                    "ui_client",
                    "analyze_logcat_run",
                    payload
                )
                val summary = result.data?.get("summary")?.asString
                _logcatSummary.value = summary
                if (summary != null) {
                    testRepository.updateRunLogcatSummary(runId, summary)
                }
            } catch (_: Exception) {
                _logcatSummary.value = null
            } finally {
                _logcatSummaryLoading.value = false
            }
        }
    }
}
