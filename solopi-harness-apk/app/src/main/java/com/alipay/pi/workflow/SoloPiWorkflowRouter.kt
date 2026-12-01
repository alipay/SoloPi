package com.alipay.pi.workflow

import android.content.Context
import android.content.pm.PackageManager
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.model.SoloPiSettings
import com.alipay.pi.data.model.AppLanguage
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestCaseSource
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.UiTreeExtractor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.testing.DirectRecordingCoordinator
import com.alipay.pi.testing.DirectRecordingState
import com.alipay.pi.testing.RecordingStartResult
import com.alipay.pi.testing.PerformanceSessionService
import com.alipay.pi.testing.StressWorkflowCoordinator
import com.alipay.pi.testing.ScreenRecordingWorkflowCoordinator
import com.alipay.pi.testing.HistoryWorkflowCoordinator
import com.alipay.pi.testing.VideoAnalysisWorkflowCoordinator
import com.alipay.pi.testing.ScanWorkflowCoordinator
import com.alipay.pi.testing.HarnessWorkflowCoordinator
import com.alipay.pi.testing.HarnessReplayIdentity
import com.alipay.pi.workflow.agent.AgentWorkflowCoordinator
import com.alipay.pi.testing.PerformanceMetrics
import com.alipay.pi.testing.PerformanceSessionUploader
import com.alipay.pi.testing.TestExecutionEngine
import com.google.gson.Gson
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SoloPiWorkflowResult(
    val success: Boolean,
    val action: String?,
    val status: String,
    val message: String,
    val errorCode: String? = null,
    val data: JsonObject = JsonObject(),
    val requiredPermission: CapabilityPermission? = null,
) {
    fun toJson(gson: Gson): String {
        val document = JsonObject().apply {
        addProperty("success", success)
        action?.let { addProperty("action", it) }
        addProperty("status", status)
        addProperty("message", message)
        errorCode?.let { addProperty("errorCode", it) }
        requiredPermission?.let { addProperty("required_permission", it.key) }
        add("data", data)
        }
        return if (action == "performance" && data.get("queryMode")?.asString == "current")
            gson.newBuilder().serializeNulls().create().toJson(document)
        else gson.toJson(document)
    }
}

internal fun performanceWorkflowStateFailure(
    session: com.alipay.pi.data.db.PerformanceSessionEntity,
    expected: String,
    gson: Gson
): SoloPiWorkflowResult? {
    if (session.status == expected) return null
    return SoloPiWorkflowResult(
        false, "performance", "failed",
        "Performance session ${session.id} is ${session.status}: ${session.errorMsg ?: "expected $expected"}",
        "PERFORMANCE_SESSION_FAILED",
        JsonObject().apply { add("session", gson.toJsonTree(session)) }
    )
}

@Singleton
class SoloPiWorkflowRouter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val testRepository: TestRepository,
    private val executionEngine: TestExecutionEngine,
    private val directRecordingCoordinator: DirectRecordingCoordinator,
    private val performanceRepository: PerformanceSessionRepository,
    private val performanceUploader: PerformanceSessionUploader,
    private val settingsRepository: SoloPiSettingsRepository,
    private val adbManager: AdbManager,
    private val gson: Gson,
    private val stressWorkflow: StressWorkflowCoordinator,
    private val screenRecordingWorkflow: ScreenRecordingWorkflowCoordinator,
    private val historyWorkflow: HistoryWorkflowCoordinator,
    private val videoAnalysisWorkflow: VideoAnalysisWorkflowCoordinator,
    private val scanWorkflow: ScanWorkflowCoordinator,
    private val harnessWorkflow: HarnessWorkflowCoordinator,
    private val agentWorkflow: AgentWorkflowCoordinator
) {
    private val recordingMutex = Mutex()
    private var lastRecordingCompletion: SoloPiWorkflowResult? = null
    private var pendingRecordingCase: Pair<String, String>? = null

    suspend fun execute(uri: String): SoloPiWorkflowResult = executeInternal(uri, false)

    /** Only called from app-owned components protected by android.permission.DUMP. */
    internal suspend fun executeProtected(uri: String): SoloPiWorkflowResult = executeInternal(uri, true)

    private suspend fun executeInternal(uri: String, protectedCaller: Boolean): SoloPiWorkflowResult {
        val request = runCatching { SoloPiWorkflowUri.parse(uri) }.getOrElse {
            return failure(null, "INVALID_WORKFLOW_URI", it.message ?: "Invalid workflow URI")
        }
        return runCatching {
            when (request.action) {
                SoloPiWorkflowAction.RECORD -> record(request)
                SoloPiWorkflowAction.REPLAY -> replay(request)
                SoloPiWorkflowAction.PERFORMANCE -> performance(request)
                SoloPiWorkflowAction.CONFIG -> config(request)
                SoloPiWorkflowAction.STATUS -> status(request)
                SoloPiWorkflowAction.STRESS -> stressWorkflow.execute(request.parameters, protectedCaller)
                SoloPiWorkflowAction.SCREEN_RECORD -> screenRecordingWorkflow.execute(request.parameters, protectedCaller)
                SoloPiWorkflowAction.HISTORY -> historyWorkflow.execute(request.parameters, protectedCaller)
                SoloPiWorkflowAction.VIDEO_ANALYSIS -> videoAnalysisWorkflow.execute(request.parameters, protectedCaller)
                SoloPiWorkflowAction.SCAN -> scanWorkflow.execute(request.parameters, protectedCaller)
                SoloPiWorkflowAction.PLUGIN -> plugin(request)
                SoloPiWorkflowAction.HARNESS -> harnessWorkflow.execute(request.parameters, protectedCaller)
                SoloPiWorkflowAction.AGENT -> agentWorkflow.execute(request.parameters, protectedCaller)
            }
        }.getOrElse {
            if (it is CancellationException) throw it
            failure(request.action, "WORKFLOW_EXECUTION_FAILED", it.message ?: it.javaClass.simpleName)
        }
    }

    private suspend fun record(request: SoloPiWorkflowRequest): SoloPiWorkflowResult = recordingMutex.withLock {
        when (request.parameters["recordMode"] ?: "normal") {
            "normal" -> startRecording(request)
            "status" -> recordingStatus(request)
            "stop" -> stopRecording(request)
            else -> error("recordMode must be 'normal', 'status' or 'stop'")
        }
    }

    private suspend fun startRecording(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        val targetPackage = required(request, "targetApp")
        require(PACKAGE_NAME.matches(targetPackage)) { "Invalid targetApp package name" }
        val appLabel = installedAppLabel(targetPackage)
        val current = directRecordingCoordinator.state.value
        require(!current.isRecording && !current.hasDraft) { "A recording or unsaved draft already exists" }
        val sessionId = request.parameters["sessionId"]?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        require(sessionId.length <= 128 && SESSION_ID.matches(sessionId)) { "Invalid sessionId" }
        if (!AccessibilityCoreService.isRunning()) {
            val result = failure(request.action, "WORKFLOW_EXECUTION_FAILED", "Accessibility service is required for direct recording")
            val permission = CapabilityPermission.ACCESSIBILITY
            return if (permission.isGranted(context)) result else result.copy(requiredPermission = permission)
        }
        val start = directRecordingCoordinator.startTarget(
            targetPackage = targetPackage,
            suggestedName = request.parameters["caseName"]?.take(MAX_CASE_NAME_LENGTH),
            suggestedIntent = request.parameters["caseDesc"]?.take(MAX_CASE_INTENT_LENGTH),
            workflowSessionId = sessionId
        )
        check(start == RecordingStartResult.STARTED) { "Recording could not start: ${start.name}" }
        lastRecordingCompletion = null
        pendingRecordingCase = null
        return success(request.action, "recording", "Direct recording started", recordingData(directRecordingCoordinator.state.value).apply {
            addProperty("targetApp", targetPackage)
            addProperty("targetAppLabel", appLabel)
        })
    }

    private fun recordingStatus(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        val current = directRecordingCoordinator.state.value
        val result = when {
            current.isRecording || current.hasDraft || (current.workflowSessionId != null && current.stoppedAtMs != null) ->
                success(request.action, if (current.isRecording) "recording" else "draft", "Recording status", recordingData(current))
            lastRecordingCompletion != null -> lastRecordingCompletion!!
            else -> success(request.action, "idle", "No recording session", JsonObject())
        }
        request.parameters["sessionId"]?.let { requested ->
            require(result.data.get("sessionId")?.takeIf { it.isJsonPrimitive }?.asString == requested) { "Recording sessionId does not match" }
        }
        return result
    }

    private suspend fun stopRecording(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        val sessionId = required(request, "sessionId")
        val draft = directRecordingCoordinator.stopWorkflow(sessionId) ?: error("Recording sessionId does not match an active recording or draft")
        require(!draft.inputTooLong) { "Input exceeded the recording limit; review the draft before saving" }
        require(draft.steps.isNotEmpty()) { "The recording contains no reusable steps" }
        val caseId = pendingRecordingCase?.takeIf { it.first == sessionId }?.second ?: UUID.randomUUID().toString().also {
            pendingRecordingCase = sessionId to it
        }
        val savedId = testRepository.saveCase(
            name = draft.suggestedName ?: "SoloPi-AI recording ${draft.startedAtMs ?: System.currentTimeMillis()}",
            intent = draft.suggestedIntent.orEmpty(), steps = draft.steps, targetPackage = draft.targetPackage,
            source = TestCaseSource.RECORDED, id = caseId
        )
        check(testRepository.getCase(savedId) != null) { "Saved recording cannot be read back" }
        directRecordingCoordinator.discardIfUnchanged(draft)
        pendingRecordingCase = null
        return success(request.action, "stopped", "Recording stopped and saved", recordingData(draft).apply {
            addProperty("caseId", savedId)
        }).also { lastRecordingCompletion = it }
    }

    private fun recordingData(state: DirectRecordingState): JsonObject = JsonObject().apply {
        addProperty("sessionId", state.workflowSessionId)
        addProperty("targetApp", state.targetPackage)
        addProperty("caseName", state.suggestedName)
        addProperty("caseDesc", state.suggestedIntent)
        addProperty("stepCount", state.steps.size)
        addProperty("startedAt", state.startedAtMs)
        addProperty("stoppedAt", state.stoppedAtMs)
        addProperty("recordingError", state.recordingError)
        addProperty("rawSkippedCount", state.rawSkippedCount)
        addProperty("unknownScrollCount", state.unknownScrollCount)
        addProperty("inputTooLong", state.inputTooLong)
    }

    private suspend fun replay(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        requireMode(request, "replayMode")
        val plan = ReplayWorkflowPlanner.create(request.parameters, testRepository.getAllCases())
        if (plan.headless) {
            require(adbManager.isLocalConnected) { "Headless replay requires a local ADB connection" }
            require(AccessibilityCoreService.isRunning()) { "Headless replay requires accessibility service" }
        }
        val selected = plan.selected
        val identity = HarnessReplayIdentity(UUID.randomUUID().toString(), selected.name, plan.requestId)
        val runId = executionEngine.runHarnessCase(selected.id, identity, plan.options)
        val run = testRepository.getRun(runId) ?: error("Replay completed without a persisted Run")
        val data = JsonObject().apply {
            addProperty("caseId", selected.id)
            addProperty("caseName", selected.name)
            addProperty("caseFingerprint", plan.fingerprint)
            plan.requestId?.let { addProperty("requestId", it) }
            addProperty("headless", plan.headless)
            addProperty("runId", run.id)
            addProperty("runStatus", run.status)
            addProperty("totalIterations", run.totalIterations)
            addProperty("passedIterations", run.passedIterations)
            addProperty("failedIterations", run.failedIterations)
        }
        return if (run.status == TestStatus.PASSED) {
            success(request.action, "passed", "Case replay passed", data)
        } else {
            failure(request.action, "REPLAY_FAILED", run.errorMsg ?: "Case replay ${run.status}", data)
        }
    }

    private suspend fun performance(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        val mode = request.parameters["mode"] ?: "normal"
        if (mode == "listItems") {
            return success(request.action, "completed", "Available performance items", JsonObject().apply {
                addProperty("queryMode", mode)
                add("items", gson.toJsonTree(PerformanceMetrics.legacyItems(performanceLanguage())))
                add("itemKeys", gson.toJsonTree(PerformanceMetrics.all))
                addProperty("total", PerformanceMetrics.all.size)
            })
        }
        if (mode == "status" || mode == "current") return performanceQuery(request, mode)
        require(mode == "normal" || mode == "display") { "mode must be 'normal' or 'display'" }
        return when (required(request, "action")) {
            "start" -> startPerformance(request, mode == "display")
            "stop" -> stopPerformance(request)
            "status" -> {
                require(mode == "display") { "status is only available in display mode" }
                val session = performanceRepository.runningSession()?.takeIf { it.workflowMode == "display" }
                success(request.action, if (session == null) "idle" else "running", "Performance display status", JsonObject().apply {
                    add("session", gson.toJsonTree(session))
                    if (session != null) {
                        val latest = performanceRepository.latestSnapshot(session.id)
                        val samples = if (latest?.metricKey != null) {
                            performanceRepository.latestMetricSnapshots(session.id).values.toList()
                        } else listOfNotNull(latest)
                        add("samples", gson.toJsonTree(samples))
                    }
                })
            }
            else -> error("Performance action must be 'start', 'stop' or 'status'")
        }
    }

    private suspend fun performanceQuery(request: SoloPiWorkflowRequest, mode: String): SoloPiWorkflowResult {
        val running = performanceRepository.runningSession()
        val session = running ?: if (mode == "status") performanceRepository.latestWorkflowSession() else null
        val latest = if (mode == "current" && running != null) performanceRepository.latestSnapshot(running.id) else null
        val latestByMetric = if (latest?.metricKey != null && running != null) performanceRepository.latestMetricSnapshots(running.id) else emptyMap()
        val items = running?.selectedItems?.split(',')?.map(String::trim)?.filter(String::isNotBlank)
            ?: if (running != null) PerformanceMetrics.all else emptyList()
        val response = if (mode == "current" && running != null && "Response" in items) {
            performanceRepository.latestResponseEvent(running.id)
        } else null
        val language = performanceLanguage()
        return success(request.action, if (running == null) "idle" else "running", "Performance $mode", JsonObject().apply {
            addProperty("queryMode", mode)
            session?.let { add("session", gson.toJsonTree(it)) }
            add("runningItems", gson.toJsonTree(PerformanceMetrics.legacyItemNames(items, language)))
            add("runningItemKeys", gson.toJsonTree(items))
            if (mode == "current") {
                add("samples", gson.toJsonTree(if (latestByMetric.isNotEmpty()) latestByMetric.values.toList() else listOfNotNull(latest)))
                val structuredValues = if (latestByMetric.isEmpty()) performanceValues(latest, items) else JsonObject().apply {
                    items.forEach { item ->
                        performanceValues(latestByMetric[item], listOf(item)).get(item)?.let { add(item, it) }
                    }
                }
                structuredValues.apply {
                    response?.let { event -> add("Response", JsonObject().apply {
                        addProperty("clickedAtMs", event.clickedAtMs)
                        addProperty("responseTimeMs", event.responseTimeMs)
                        addProperty("refreshTimeMs", event.refreshTimeMs)
                        addProperty("changeEventCount", event.changeEventCount)
                    }) }
                }
                add("structuredValues", structuredValues)
                add("values", com.alipay.pi.testing.PerformanceDisplayValues.format(items, structuredValues, language, running?.targetPackage))
                if (latestByMetric.isEmpty()) {
                    latest?.let { addProperty("sampledAt", it.timestampMs) }
                } else {
                    add("sampledAtByMetric", JsonObject().apply {
                        latestByMetric.forEach { (metric, sample) -> addProperty(metric, sample.timestampMs) }
                    })
                }
            }
        })
    }

    private fun performanceLanguage(): String {
        val tags = AppLanguage.selectedTags(context).substringBefore(',')
        val locale = if (tags.isNotBlank()) java.util.Locale.forLanguageTag(tags) else context.resources.configuration.locales[0]
        return if (locale.language != "zh") "en" else if (locale.country in setOf("TW", "HK", "MO") || locale.script == "Hant") "zh-TW" else "zh-CN"
    }

    private fun performanceValues(snapshot: com.alipay.pi.data.model.PerformanceSnapshot?, items: List<String>): JsonObject {
        val result = JsonObject()
        if (snapshot == null) return result
        val source = gson.toJsonTree(snapshot).asJsonObject
        val fields = mapOf(
            "CPU" to listOf("appCpuPercent", "totalCpuPercent", "processes"),
            "Memory" to listOf("appPssMb", "appPrivateDirtyMb", "totalMemMb", "availMemMb"),
            "Status" to listOf("processVmSizeMb", "processVmRssMb", "processThreadCount", "processes"),
            "FPS" to listOf("fps", "jankyFrames", "totalFrames", "windowJankyFrames", "windowMaxFrameMs", "windowJankPercent", "frameSampledAtMs", "frameActivity", "legacyFpsEstimate", "legacyJankyFrames", "legacyMaxFrameMs", "legacyJankPercent"),
            "Network" to listOf("rxSpeedKbS", "txSpeedKbS", "deviceRxBytes", "deviceTxBytes", "appUidRxBytes", "appUidTxBytes", "appUidTrafficSampledAtMs", "appUidTrafficPartial", "appUidTrafficSource", "appUidRxSpeedKbS", "appUidTxSpeedKbS", "processes"),
            "Battery" to listOf("batteryCurrentMa", "batteryVoltageMv", "batteryPowerMw"),
            "Temperature" to listOf("cpuTemperatureC", "batteryTemperatureC")
        )
        items.forEach { item ->
            val values = JsonObject()
            fields[item].orEmpty().forEach { key -> source.get(key)?.takeUnless { it.isJsonNull }?.let { values.add(key, it) } }
            if (values.size() > 0) result.add(item, values)
        }
        return result
    }

    private suspend fun startPerformance(request: SoloPiWorkflowRequest, display: Boolean): SoloPiWorkflowResult {
        val targetPackage = request.parameters["targetApp"]?.takeIf(String::isNotBlank)
            ?: currentForegroundPackage()
            ?: error("targetApp is required when the foreground package is unavailable")
        require(PACKAGE_NAME.matches(targetPackage)) { "Invalid targetApp package name" }
        val appLabel = installedAppLabel(targetPackage)
        val intervalMs = request.parameters["intervalMs"]?.toLongOrNull()?.coerceIn(1_000L, 30_000L) ?: 3_000L
        val sessionId = request.parameters["sessionId"]?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        require(sessionId.length <= 128 && sessionId.matches(Regex("^[A-Za-z0-9_-]+$"))) { "Invalid sessionId" }
        require(performanceRepository.getSession(sessionId) == null) { "Performance sessionId already exists" }
        val items = PerformanceMetrics.parse(request.parameters["items"])
        val samplingPolicy = request.parameters["sampling_policy"]?.takeIf(String::isNotBlank) ?: "snapshot"
        require(samplingPolicy == "snapshot" || samplingPolicy == "legacy_per_metric") { "Unsupported sampling_policy" }
        if (display) {
            require(request.parameters["items"] != null) { "Parameter 'items' is required" }
            val permission = CapabilityPermission.OVERLAY
            if (!permission.isGranted(context)) {
                return failure(request.action, "WORKFLOW_EXECUTION_FAILED", "Overlay permission is required")
                    .copy(requiredPermission = permission)
            }
        }
        PerformanceSessionService.start(
            context,
            sessionId,
            request.parameters["name"]?.takeIf(String::isNotBlank) ?: "Scheme performance: $appLabel",
            targetPackage,
            intervalMs,
            items,
            display,
            if (display) "display" else if (samplingPolicy == "legacy_per_metric") "legacy_per_metric" else "normal",
            samplingPolicy
        )
        val session = awaitSession(sessionId) ?: error("Performance session start timed out")
        performanceWorkflowStateFailure(session, PerformanceSessionStatus.RUNNING, gson)?.let { return it }
        return success(request.action, "recording", "Performance session started", JsonObject().apply {
            add("session", gson.toJsonTree(session))
            addProperty("requestedItems", items.joinToString(","))
            addProperty("metricPolicy", "selected_metrics")
        })
    }

    private suspend fun stopPerformance(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        val running = performanceRepository.runningSession() ?: error("No performance session is running")
        val requestedMode = request.parameters["mode"] ?: "normal"
        val expectedMode = if (running.workflowMode == "legacy_per_metric") "normal" else (running.workflowMode ?: "normal")
        require(expectedMode == requestedMode) { "Performance session mode does not match" }
        if (request.parameters["mode"] == "display") require(!request.parameters["sessionId"].isNullOrBlank()) {
            "sessionId is required to stop a display session"
        }
        request.parameters["sessionId"]?.let { require(it == running.id) { "Performance sessionId does not match the running session" } }
        PerformanceSessionService.stop(context, running.id)
        val stopped = awaitTerminalSession(running.id) ?: error("Performance session stop timed out")
        require(stopped.status != PerformanceSessionStatus.RUNNING) { "Performance session stop timed out" }
        performanceWorkflowStateFailure(stopped, PerformanceSessionStatus.COMPLETED, gson)?.let { return it }
        val data = JsonObject().apply { add("session", gson.toJsonTree(stopped)) }
        request.parameters["url"]?.takeIf(String::isNotBlank)?.let { url ->
            val upload = performanceUploader.upload(stopped.id, url)
            data.add("upload", gson.toJsonTree(upload))
        }
        return success(request.action, stopped.status, "Performance session stopped", data)
    }

    private suspend fun config(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        val action = request.parameters["action"] ?: if ("key" in request.parameters && "value" in request.parameters) "set" else ""
        return when (action) {
            "list" -> {
                val current = settingsRepository.settingsFlow.first()
                success(request.action, "completed", "Available configuration", JsonObject().apply {
                    addProperty("configAction", action)
                    addProperty("count", SoloPiConfigCatalog.entries.size)
                    add("configs", gson.toJsonTree(SoloPiConfigCatalog.entries.map { configData(it, current) }))
                })
            }
            "get", "set" -> {
                val key = required(request, "key")
                val spec = SoloPiConfigCatalog.find(key) ?: error("Unsupported config key: $key")
                if (action == "set") {
                    require(spec.writable) { "This config must be changed in Settings" }
                    val value = request.parameters["value"] ?: error("Workflow parameter 'value' is required")
                    val parsed = spec.parse(value)
                    if (spec.appLanguage) {
                        val tag = AppLanguage.tag(parsed as Int)
                        withContext(Dispatchers.Main.immediate) {
                            AppLanguage.select(context, tag)
                        }
                    } else {
                        val writer = requireNotNull(spec.write)
                        settingsRepository.updateSetting { writer(it, parsed) }
                    }
                }
                val current = settingsRepository.settingsFlow.first()
                success(request.action, "completed", if (action == "set") "Configuration updated" else "Configuration value", JsonObject().apply {
                    addProperty("configAction", action)
                    add("config", configData(spec, current))
                    addProperty("key", key)
                    if (!spec.sensitive) configValue(spec, current)?.let { addProperty("value", it.toString()) }
                })
            }
            else -> error("Config action must be 'list', 'get' or 'set'")
        }
    }

    private fun configData(spec: WorkflowConfigSpec, settings: SoloPiSettings) = JsonObject().apply {
        addProperty("key", spec.key)
        addProperty("alias", spec.alias)
        addProperty("type", spec.type)
        addProperty("description", spec.description)
        addProperty("writable", spec.writable)
        addProperty("sensitive", spec.sensitive)
        addProperty("redacted", spec.sensitive)
        spec.min?.let { addProperty("min", it) }
        spec.max?.let { addProperty("max", it) }
        if (!spec.sensitive) configValue(spec, settings)?.let { add("value", gson.toJsonTree(it)) }
    }

    private fun configValue(spec: WorkflowConfigSpec, settings: SoloPiSettings): Any? =
        if (spec.appLanguage) AppLanguage.code(AppLanguage.selectedTags(context)) else requireNotNull(spec.read)(settings)

    private suspend fun status(request: SoloPiWorkflowRequest): SoloPiWorkflowResult = when (required(request, "type")) {
        "status" -> {
            val recording = directRecordingCoordinator.state.value
            val performance = performanceRepository.runningSession()
            val controllerStatus = when {
                recording.isRecording -> "recording"
                performance != null -> "performance"
                else -> "none"
            }
            success(request.action, "completed", "Current controller status", JsonObject().apply {
                addProperty("status", if (recording.isRecording) "record" else "none")
                addProperty("controllerStatus", controllerStatus)
                addProperty("recording", recording.isRecording)
                addProperty("recordedSteps", recording.steps.size)
                addProperty("performanceSessionId", performance?.id)
            })
        }
        "page" -> {
            val root = AccessibilityCoreService.instance?.getActiveWindowRoot() ?: error("No active window")
            val tree: JsonObject
            val page: String
            try {
                tree = StatusPageTree.capture(root)
                page = UiTreeExtractor().extractRoot(root)
            } finally { @Suppress("DEPRECATION") root.recycle() }
            success(request.action, "completed", "Current page captured", JsonObject().apply {
                add("page", tree)
                addProperty("pageText", page)
                addProperty("method", "accessibility")
            })
        }
        else -> error("Status type must be 'status' or 'page'")
    }

    @Suppress("DEPRECATION")
    private fun installedAppLabel(packageName: String): String {
        val info = try {
            context.packageManager.getApplicationInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            error("Target app is not installed: $packageName")
        }
        return context.packageManager.getApplicationLabel(info).toString()
    }

    private fun currentForegroundPackage(): String? {
        val root = AccessibilityCoreService.instance?.getActiveWindowRoot() ?: return null
        return try {
            root.packageName?.toString()?.takeIf { PACKAGE_NAME.matches(it) && it != context.packageName }
        } finally {
            root.recycle()
        }
    }

    private suspend fun awaitSession(id: String): com.alipay.pi.data.db.PerformanceSessionEntity? {
        repeat(50) {
            performanceRepository.getSession(id)?.let { return it }
            delay(100L)
        }
        return null
    }

    private suspend fun awaitTerminalSession(id: String): com.alipay.pi.data.db.PerformanceSessionEntity? {
        repeat(50) {
            performanceRepository.getSession(id)?.let { if (it.status != PerformanceSessionStatus.RUNNING) return it }
            delay(100L)
        }
        return performanceRepository.getSession(id)
    }

    private fun requireMode(request: SoloPiWorkflowRequest, key: String) {
        val mode = request.parameters[key] ?: "normal"
        require(mode == "normal") { "$key must be 'normal'" }
    }

    private fun required(request: SoloPiWorkflowRequest, key: String): String =
        request.parameters[key]?.takeIf(String::isNotBlank)
            ?: error("Workflow parameter '$key' is required")

    private fun plugin(request: SoloPiWorkflowRequest): SoloPiWorkflowResult {
        val action = request.parameters["action"]
        if (action != "list") return failure(request.action, "PLUGIN_ACTION_UNSUPPORTED",
            if (action.isNullOrBlank()) "Plugin action is required" else "Dynamic plugin changes are not supported")
        val capabilities = com.alipay.pi.compat.SoloPiCompatibilityCatalog
        return success(request.action, "completed", "Plugin compatibility", JsonObject().apply {
            add("plugins", com.google.gson.JsonArray())
            addProperty("total", 0)
            add("importFiles", com.google.gson.JsonArray())
            addProperty("importFilesTruncated", false)
            addProperty("pathAvailable", false)
            addProperty("mutationTransport", "unsupported")
            addProperty("dynamicCodePolicy", capabilities.DYNAMIC_CODE_POLICY)
            add("builtInReplacements", gson.toJsonTree(capabilities.capabilities))
        })
    }

    private fun success(
        action: SoloPiWorkflowAction,
        status: String,
        message: String,
        data: JsonObject = JsonObject()
    ) = SoloPiWorkflowResult(true, action.wireName, status, message, data = data)

    private fun failure(
        action: SoloPiWorkflowAction?,
        code: String,
        message: String,
        data: JsonObject = JsonObject()
    ) = SoloPiWorkflowResult(false, action?.wireName, "failed", message, code, data)

    private companion object {
        val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
        val SESSION_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
        const val MAX_CASE_NAME_LENGTH = 120
        const val MAX_CASE_INTENT_LENGTH = 500
    }
}
