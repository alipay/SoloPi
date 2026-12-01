package com.alipay.pi.testing

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.data.model.OpenAIToolCallMsg
import com.alipay.pi.data.model.LogcatAnalysis
import com.alipay.pi.data.model.LogcatCrashEntry
import com.alipay.pi.data.model.LogcatTagSummary
import com.alipay.pi.data.model.PerformanceSnapshot
import com.alipay.pi.data.model.PostProcessStatus
import com.alipay.pi.data.model.TestCaseSource
import com.alipay.pi.data.model.TestStatus
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.data.model.GlobalReplayParameters
import com.alipay.pi.data.model.TestStepResult
import com.alipay.pi.data.repository.ConversationRepository
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.a2a.A2ARegistry
import com.alipay.pi.a2a.A2ARole
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.ReplayPermissionRequirement
import com.alipay.pi.skill.ToolCall
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Core engine that (1) replays a saved [TestStep] sequence deterministically through the
 * existing [SkillRegistry] execution path, capturing per-step screenshots and producing a
 * [com.alipay.pi.data.db.TestReportEntity]; and (2) records a new test case from the tool
 * calls already persisted in an Agent conversation.
 *
 * Execution goes through [SkillRegistry.executeTool] — the same path the Agent Loop uses —
 * so the accessibility → ADB → shell fallback strategy and all 18 phone tools are reused
 * without duplication. Screenshots are decoded from the phone_screenshot tool's base64
 * response and written to filesDir/test_screenshots/<reportId>/<evidenceId>.png.
 */
@Singleton
class TestExecutionEngine @Inject constructor(
    private val testRepository: TestRepository,
    private val skillRegistryProvider: javax.inject.Provider<SkillRegistry>,
    private val conversationRepository: ConversationRepository,
    private val performanceCollector: PerformanceCollector,
    private val logcatCollector: LogcatCollector,
    private val evidenceStorage: EvidenceStorage,
    private val postProcessSummaryCache: PostProcessSummaryCache,
    private val a2aRegistry: A2ARegistry,
    private val soloPiSettingsRepository: SoloPiSettingsRepository,
    private val replayRemoteParameterLoader: ReplayRemoteParameterLoader,
    private val replayTargetCoordinator: ReplayTargetCoordinator,
    private val operationGate: TestOperationGate,
    private val adbManager: com.alipay.pi.service.adb.AdbManager,
    private val gson: Gson,
    private val screenshotJudge: ScreenshotJudge,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: Context
) {
    /** Lazy access to the registry — breaks the construction-time cycle with SkillRegistry's provider, which now injects this engine. */
    private val skillRegistry: SkillRegistry get() = skillRegistryProvider.get()

    fun cancelReplay(): Boolean = operationGate.cancelExecution()
    fun refreshReplayNotification() {
        operationGate.withCancellableExecution { token -> runCatching { ReplayNotification.show(context, token) } }
    }
    /**
     * Replay multiple cases into ONE merged TestRun (多用例合并报告, one report). Each case runs
     * once; a failed case does not stop subsequent cases. Returns the per-iteration reportIds.
     */
    suspend fun replayAll(caseIds: List<String>): List<String> {
        if (caseIds.isEmpty()) return emptyList()
        val runId = runCases(caseIds, iterationsPerCase = 1, runName = null)
        return testRepository.getReportsByRun(runId).map { it.id }
    }

    /** Replay a single case once and return its reportId (creates a 1×1 TestRun). */
    suspend fun replay(caseId: String, options: ReplayOptions = ReplayOptions()): String {
        val runId = runCases(listOf(caseId), iterationsPerCase = 1, runName = null, options = options)
        return testRepository.getReportsByRun(runId).firstOrNull()?.id ?: runId
    }

    /**
     * Run [iterationsPerCase] iterations of each case in [caseIds], aggregating everything into a
     * single TestRun (压测 / 多用例合并报告). Returns the runId. Each iteration reuses
     * [executeOnce] and produces its own TestReportEntity tagged with runId + iterationIndex;
     * performance/logcat are aggregated and the TestRun is persisted at the end. A failed case or
     * iteration does not abort the run — the failure is recorded and execution continues.
     */
    suspend fun runCases(caseIds: List<String>, iterationsPerCase: Int, runName: String?, options: ReplayOptions = ReplayOptions()): String =
        runCasesInternal(caseIds, iterationsPerCase, runName, runId = "", parameterSets = null, resolvedCaseVariants = null, options = options)

    /**
     * Deterministic single-case execution for callers that only need the test verdict. Optional
     * A2A/LLM report enrichment is deliberately skipped so an unavailable model cannot delay the
     * terminal result; full run plans continue to await post-processing for evidence gating.
     */
    suspend fun runSingleCase(caseId: String, includePostProcessing: Boolean = true, options: ReplayOptions = ReplayOptions()): String =
        runCasesInternal(
            caseIds = listOf(caseId),
            iterationsPerCase = 1,
            runName = null,
            runId = "",
            parameterSets = null,
            resolvedCaseVariants = null,
            includePostProcessing = includePostProcessing,
            options = options
        )

    suspend fun runCasesParameterized(
        caseIds: List<String>,
        iterationsPerVariant: Int,
        runName: String?,
        parameterSets: List<Map<String, String>>,
        options: ReplayOptions = ReplayOptions()
    ): String {
        require(parameterSets.isNotEmpty()) { "parameterSets must not be empty" }
        return runCasesInternal(caseIds, iterationsPerVariant, runName, runId = "", parameterSets, resolvedCaseVariants = null, options = options)
    }

    /**
     * Variant of [runCases] that lets an orchestrator supply a predetermined [runId] so multiple
     * per-case executions across A2A Executor agents aggregate into ONE TestRun. When [runId] is
     * null a fresh UUID is generated (the common UI / skill path). All iterations of all cases in
     * this call are written against the same [runId].
     */
    suspend fun runCases(caseIds: List<String>, iterationsPerCase: Int, runName: String?, runId: String): String {
        return runCasesInternal(caseIds, iterationsPerCase, runName, runId, parameterSets = null, resolvedCaseVariants = null)
    }

    internal suspend fun runHarnessCase(caseId: String, identity: HarnessReplayIdentity, options: ReplayOptions): String =
        runCasesInternal(
            caseIds = listOf(caseId), iterationsPerCase = 1,
            runName = "Scheme replay: ${identity.caseName}", runId = identity.runId,
            parameterSets = null, resolvedCaseVariants = null, options = options,
            harnessIdentity = identity
        )

    suspend fun runCasesWithResolvedParameters(
        caseIds: List<String>,
        iterationsPerCase: Int,
        runName: String?,
        caseParameterSets: Map<String, List<Map<String, String>>>,
        options: ReplayOptions = ReplayOptions()
    ): String {
        require(caseParameterSets.keys == caseIds.toSet()) { "Resolved parameter cases do not match caseIds" }
        require(caseParameterSets.values.all { it.isNotEmpty() }) { "Every case requires at least one parameter set" }
        return runCasesInternal(
            caseIds,
            iterationsPerCase,
            runName,
            runId = "",
            parameterSets = null,
            resolvedCaseVariants = caseParameterSets,
            options = options
        )
    }

    private suspend fun runCasesInternal(
        caseIds: List<String>,
        iterationsPerCase: Int,
        runName: String?,
        runId: String,
        parameterSets: List<Map<String, String>>?,
        resolvedCaseVariants: Map<String, List<Map<String, String>>>?,
        includePostProcessing: Boolean = true,
        options: ReplayOptions = ReplayOptions(),
        harnessIdentity: HarnessReplayIdentity? = null
    ): String {
        check(operationGate.tryStartExecution(harnessIdentity)) { "Another test recording or execution is active" }
        val notificationToken = requireNotNull(operationGate.currentExecutionToken())
        var cancelledRunId: String? = null
        var cancellationObserved = false
        return try {
            val showControls = soloPiSettingsRepository.settingsFlow.first().automationFloatingControls
            val overlayTarget = if (showControls) caseIds.firstOrNull()?.let { testRepository.getCase(it)?.targetPackage } else null
            if (showControls) operationGate.setReplayControls(notificationToken, overlayTarget)
            if (showControls) withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                com.alipay.pi.service.accessibility.AccessibilityCoreService.instance?.showReplayControls(notificationToken, overlayTarget)
            }
            runCatching { ReplayNotification.show(context, notificationToken) }
            try {
                coroutineScope {
                    operationGate.attachExecution(currentCoroutineContext().job)
                    try {
                        runCasesUnlocked(
                            caseIds,
                            iterationsPerCase,
                            runName,
                            runId,
                            parameterSets,
                            resolvedCaseVariants,
                            includePostProcessing,
                            options
                        )
                    } catch (cancelled: ReplayCancelledRun) {
                        cancelledRunId = cancelled.runId
                        throw cancelled
                    }
                }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!operationGate.isCancellationRequested()) throw cancelled
                cancelledRunId ?: throw cancelled
            }
        } catch (cancelled: CancellationException) {
            cancellationObserved = true
            throw cancelled
        } finally {
            withContext(NonCancellable + kotlinx.coroutines.Dispatchers.Main.immediate) {
                com.alipay.pi.service.accessibility.AccessibilityCoreService.instance?.hideReplayControls(notificationToken)
            }
            val outcome = harnessIdentity?.let { identity ->
                withContext(NonCancellable) {
                    val run = runCatching { testRepository.getRun(identity.runId) }.getOrNull()
                    HarnessReplayOutcome(
                        status = run?.status,
                        totalIterations = run?.totalIterations ?: 0,
                        passedIterations = run?.passedIterations ?: 0,
                        failedIterations = run?.failedIterations ?: 0,
                        wasCancelled = cancellationObserved
                    )
                }
            }
            operationGate.finishExecution(outcome)
            runCatching { ReplayNotification.dismiss(context, notificationToken) }
        }
    }

    private suspend fun runCasesUnlocked(
        caseIds: List<String>,
        iterationsPerCase: Int,
        runName: String?,
        runId: String,
        parameterSets: List<Map<String, String>>?,
        resolvedCaseVariants: Map<String, List<Map<String, String>>>?,
        includePostProcessing: Boolean,
        options: ReplayOptions
    ): String {
        val resolvedRunId = runId.ifBlank { UUID.randomUUID().toString() }
        val runStart = System.currentTimeMillis()
        val iterations = iterationsPerCase.coerceAtLeast(1)
        val caseVariants = try {
            currentCoroutineContext().ensureActive()
            evidenceStorage.requireNewRunAllowed()
            require(options.caseFingerprints.keys.all { it in caseIds }) { "Fingerprint supplied for a case outside the run" }
            require(options.targetPackageOverride == null || caseIds.size == 1) { "Target override requires a single case" }
            val allowTargetOverride = options.targetPackageOverride == null ||
                soloPiSettingsRepository.settingsFlow.first().allowReplayDifferentApp
            caseIds.map { caseId ->
                val savedCase = testRepository.getCase(caseId) ?: error("Test case not found: $caseId")
                ReplayCaseFingerprint.validate(savedCase, options.caseFingerprints[caseId])
                val savedSteps = LegacyActionReplayUpgrade.apply(savedCase, testRepository.decodeSteps(savedCase.stepsJson))
                val (case, steps) = options.targetPackageOverride?.let {
                    ReplayTargetOverride.apply(savedCase, savedSteps, it, allowTargetOverride)
                } ?: (savedCase to savedSteps)
                check(steps.isNotEmpty()) { "Test case '$caseId' has no steps to execute" }
                val config = testRepository.decodeCaseParameterConfig(case.parameterConfigJson)
                val evaluated = TestCaseParameterConfigs.evaluate(config)
                check(evaluated.isSuccess) { "Case '$caseId' has invalid parameter config: ${evaluated.error}" }
                val defaults = TestCaseParameterConfigs.defaultVariables(evaluated.config)
                val variants = resolvedCaseVariants?.get(caseId)
                    ?: parameterSets?.map { defaults + it }
                    ?: evaluated.variants
                check(variants.isNotEmpty()) { "Case '$caseId' has no parameter variants" }
                CaseVariants(case, steps, variants)
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                testRepository.saveRun(
                    runId = resolvedRunId,
                    name = runName ?: "测试运行",
                    intent = "{}",
                    status = TestStatus.ABORTED,
                    totalCases = caseIds.size,
                    totalIterations = caseIds.size * iterations,
                    passedIterations = 0,
                    failedIterations = 0,
                    durationMs = System.currentTimeMillis() - runStart,
                    aggregatePerf = null,
                    aggregateLogcat = null,
                    errorMsg = "Replay cancelled during preparation"
                )
                testRepository.updateRunPostProcessStatus(resolvedRunId, PostProcessStatus.DEGRADED)
            }
            throw ReplayCancelledRun(resolvedRunId)
        }
        val reportIds = mutableListOf<String>()
        var firstError: String? = null
        var cancellation: CancellationException? = null
        try {
            for (plan in caseVariants) {
                plan.variants.forEachIndexed { variantIndex, variables ->
                    for (iter in 0 until iterations) {
                        currentCoroutineContext().ensureActive()
                        val iterationIndex = variantIndex * iterations + iter
                        try {
                            reportIds += executeOnce(plan.case, plan.steps, resolvedRunId, iterationIndex, variables, options)
                        } catch (e: CancellationException) {
                            if (e is ReplayCancelledWithReport) {
                                reportIds += e.reportId
                            } else {
                                val reportId = UUID.randomUUID().toString()
                                withContext(NonCancellable) {
                                    testRepository.saveReport(
                                        caseId = plan.case.id,
                                        caseName = plan.case.name,
                                        status = TestStatus.ABORTED,
                                        results = emptyList(),
                                        durationMs = 0,
                                        errorMsg = "Replay cancelled during preparation",
                                        reportId = reportId,
                                        runId = resolvedRunId,
                                        iterationIndex = iterationIndex
                                    )
                                }
                                reportIds += reportId
                            }
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "runCases: case=${plan.case.id} variant=$variantIndex iter=$iter threw: ${e.message}")
                            if (firstError == null) firstError = e.message
                            reportIds += testRepository.saveReport(
                                caseId = plan.case.id,
                                caseName = plan.case.name,
                                status = TestStatus.ABORTED,
                                results = emptyList(),
                                durationMs = 0,
                                errorMsg = e.message ?: "Replay preparation failed",
                                runId = resolvedRunId,
                                iterationIndex = iterationIndex
                            )
                        }
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
        } catch (e: CancellationException) {
            cancellation = e
            firstError = "Replay cancelled"
        }
        val replayJob = currentCoroutineContext().job
        val completedBeforeCancel = operationGate.beginCompletion()
        return withContext(NonCancellable) {
        if (!replayJob.isActive || !completedBeforeCancel) {
            cancellation = cancellation ?: CancellationException("Replay cancelled")
            firstError = firstError ?: "Replay cancelled"
        }
        val reports = reportIds.mapNotNull { testRepository.getReport(it) }
        // Merge per-report logcat files into a single run-level file
        var aggregateQuotaError: String? = null
        val aggregateLogcatPath = try {
            testRepository.aggregateLogcatFile(reports, resolvedRunId)
        } catch (error: EvidenceQuotaExceededException) {
            aggregateQuotaError = error.message ?: "Test evidence storage quota reached"
            if (firstError == null) firstError = aggregateQuotaError
            null
        }
        val passedIters = reports.count { it.status == TestStatus.PASSED }
        val failedIters = reports.count { it.status == TestStatus.FAILED || it.status == TestStatus.ABORTED }
        val status = ReplayRunStatus.aggregate(reports.map { it.status }, cancellation != null, aggregateQuotaError != null)
        testRepository.saveRun(
            runId = resolvedRunId,
            name = runName ?: defaultRunName(caseIds, iterations, caseVariants.map { it.variants.size }),
            intent = gson.toJson(JsonObject().apply {
                addProperty("schemaVersion", 1)
                addProperty(
                    "parameterSource",
                    when {
                        resolvedCaseVariants != null -> "run_snapshot"
                        parameterSets != null -> "explicit"
                        else -> "case_config"
                    }
                )
                addProperty("iterationsPerCase", iterations)
                add("caseVariants", JsonObject().apply {
                    caseVariants.forEach { plan -> add(plan.case.id, gson.toJsonTree(plan.variants)) }
                })
            }),
            status = status,
            totalCases = caseIds.size,
            totalIterations = caseVariants.sumOf { it.variants.size * iterations },
            passedIterations = passedIters,
            failedIterations = failedIters,
            durationMs = System.currentTimeMillis() - runStart,
            aggregatePerf = testRepository.aggregatePerf(reports),
            aggregateLogcat = testRepository.aggregateLogcat(reports),
            aggregateLogcatPath = aggregateLogcatPath,
            errorMsg = firstError
        )

        if (includePostProcessing && cancellation == null) {
            postProcessRun(resolvedRunId, reports, aggregateLogcatPath)
        } else {
            testRepository.updateRunPostProcessStatus(resolvedRunId,
                if (cancellation == null) PostProcessStatus.SKIPPED else PostProcessStatus.DEGRADED)
        }

        if (cancellation != null) throw ReplayCancelledRun(resolvedRunId)
        resolvedRunId
        }
    }

    private suspend fun defaultRunName(caseIds: List<String>, iterations: Int, variantCounts: List<Int>): String {
        val names = caseIds.mapNotNull { testRepository.getCase(it)?.name }
        val variants = variantCounts.firstOrNull() ?: 1
        val parameterizedExecutions = variantCounts.sum()
        return when {
            variants > 1 && caseIds.size == 1 -> "${names.firstOrNull() ?: "用例"}×$variants 组参数×$iterations"
            parameterizedExecutions > caseIds.size -> "组合(${caseIds.size}用例·$parameterizedExecutions 组参数执行×$iterations)"
            caseIds.size == 1 && iterations == 1 -> names.firstOrNull() ?: "测试运行"
            caseIds.size == 1 -> "${names.firstOrNull() ?: "用例"}×$iterations"
            iterations == 1 -> "组合运行(${caseIds.size}用例)"
            else -> "组合(${caseIds.size}用例×$iterations)"
        }
    }

    private data class CaseVariants(
        val case: com.alipay.pi.data.db.TestCaseEntity,
        val steps: List<TestStep>,
        val variants: List<Map<String, String>>
    )

    private class ReplayCancelledWithReport(val reportId: String) : CancellationException("Replay cancelled")
    private class ReplayCancelledRun(val runId: String) : CancellationException("Replay cancelled")

    /**
     * Execute one case once, producing a TestReportEntity tagged with [runId]/[iterationIndex].
     * Captures per-step screenshots, performance snapshots, and a logcat analysis. Returns reportId.
     */
    private suspend fun executeOnce(
        case: com.alipay.pi.data.db.TestCaseEntity,
        rawSteps: List<TestStep>,
        runId: String,
        iterationIndex: Int,
        runVariables: Map<String, String>,
        options: ReplayOptions
    ): String {
        val caseId = case.id
        if (rawSteps.isEmpty()) {
            Log.w(TAG, "executeOnce: caseId=$caseId has 0 steps — skipping")
            error("Test case '$caseId' has no steps to execute")
        }
        val compatibilitySettings = soloPiSettingsRepository.settingsFlow.first()
        val globalVariables = parseGlobalVariables(compatibilitySettings.globalSettings)
        val steps = rawSteps
        Log.i(
            TAG,
            "executeOnce start: caseId=$caseId iter=$iterationIndex, runtime=${steps.size} source steps"
        )
        if (steps.isEmpty()) error("Test case '$caseId' has no executable steps")
        val reportId = UUID.randomUUID().toString()
        val screenshotDir = File(context.filesDir, "${EvidenceStorage.SCREENSHOT_DIR}/$reportId").apply { mkdirs() }

        val targetPkg = case.targetPackage.orEmpty()
        if (targetPkg.isNotBlank() && context.packageManager.getLaunchIntentForPackage(targetPkg) == null) {
            error("Replay preparation failed: target application is unavailable or cannot be launched: $targetPkg")
        }
        if (!compatibilitySettings.allowReplayDifferentApp && targetPkg.isNotBlank()) {
            val mismatchedTarget = steps.asSequence()
                .filter { it.toolName in PACKAGE_SCOPED_TOOLS }
                .mapNotNull { it.arguments["package_name"]?.toString() ?: it.arguments["package"]?.toString() }
                .firstOrNull { it != targetPkg }
            if (mismatchedTarget != null) {
                error("Case targets $targetPkg but contains an action for $mismatchedTarget; enable allowReplayDifferentApp to continue")
            }
        }
        if ((options.restartApp ?: compatibilitySettings.restartAppOnPlay) && targetPkg.isNotBlank()) {
            require(options.restartApp != true || targetPkg != context.packageName) {
                "Replay preparation failed: cannot restart the controller application"
            }
            val launchTool = if (targetPkg == context.packageName) "phone_open_app" else "phone_reload_app"
            val launchResult = skillRegistry.executeTool(
                ToolCall(
                    id = UUID.randomUUID().toString(),
                    name = launchTool,
                    arguments = JsonObject().apply { addProperty("package_name", targetPkg) }
                )
            )
            val launchFailure = toolFailureMessage(launchResult)
            if (launchFailure != null && launchTool == "phone_reload_app" && options.restartApp != true) {
                Log.w(TAG, "Unable to restart $targetPkg; falling back to opening it: $launchFailure")
                val fallbackResult = skillRegistry.executeTool(
                    ToolCall(
                        id = UUID.randomUUID().toString(),
                        name = "phone_open_app",
                        arguments = JsonObject().apply { addProperty("package_name", targetPkg) }
                    )
                )
                toolFailureMessage(fallbackResult)?.let {
                    error("Replay preparation failed for $targetPkg: restart=$launchFailure; open=$it")
                }
            } else if (launchFailure != null) {
                error("Replay preparation failed for $targetPkg: $launchFailure")
            }
            delay(500L)
            check(replayTargetCoordinator.confirmLaunched(targetPkg)) {
                "Replay preparation failed: launched target did not remain verifiably in the foreground: $targetPkg"
            }
        } else if (options.restartApp == true && targetPkg.isBlank()) {
            error("Replay preparation failed: target package is required for restart")
        } else if (targetPkg.isNotBlank()) {
            require(options.targetPackageOverride == null || targetPkg != context.packageName) {
                "Cannot use the controller as a replay target"
            }
            check(replayTargetCoordinator.prepareExisting(targetPkg)) {
                "Replay preparation failed: existing target task is unavailable, ambiguous, or not on the primary display: $targetPkg; bring it to the foreground or connect local ADB"
            }
        }
        val startMs = System.currentTimeMillis()
        val deviceSnapshot = ReplayDeviceSnapshot.capture(context)
        val attemptTrace = ReplayAttemptTrace()
        val results = mutableListOf<TestStepResult>()
        var resolvedSnapshotBytes = 0
        val controlDecisions = JsonArray()
        var decisionBytes = 0
        var decisionsTruncated = false
        val perfSnapshots = mutableListOf<PerformanceSnapshot>()
        var firstError: String? = null
        var aborted = false

        // Start logcat collection for the target app
        val logcatFile = File(context.filesDir, "${EvidenceStorage.LOGCAT_DIR}/$reportId.logcat").apply {
            parentFile?.mkdirs()
        }
        val targetPid = if (targetPkg.isNotBlank()) logcatCollector.pidOf(targetPkg) else -1
        logcatCollector.start(targetPid, logcatFile)
        val performanceSession = performanceCollector.newSession()

        // Helper to collect a performance snapshot (works even without targetPackage;
        // app-specific fields like PSS/gfx will be null but system metrics still collected)
        suspend fun collectPerf(stepId: String? = null) {
            try {
                val pkg = targetPkg.ifBlank { context.packageName }
                val snap = performanceSession.sample(pkg)
                perfSnapshots += PerformanceSnapshot(
                    timestampMs = snap.timestampMs, stepId = stepId,
                    appPssMb = snap.appPssMb, appPrivateDirtyMb = snap.appPrivateDirtyMb,
                    processVmSizeMb = snap.processVmSizeMb, processVmRssMb = snap.processVmRssMb,
                    processThreadCount = snap.processThreadCount,
                    totalMemMb = snap.totalMemMb, availMemMb = snap.availMemMb,
                    appCpuPercent = snap.appCpuPercent, totalCpuPercent = snap.totalCpuPercent,
                    fps = snap.fps, jankyFrames = snap.jankyFrames, totalFrames = snap.totalFrames,
                    windowJankyFrames = snap.windowJankyFrames,
                    windowMaxFrameMs = snap.windowMaxFrameMs,
                    windowJankPercent = snap.windowJankPercent,
                    frameSampledAtMs = snap.frameSampledAtMs,
                    frameActivity = snap.frameActivity,
                    legacyFpsEstimate = snap.legacyFpsEstimate,
                    legacyJankyFrames = snap.legacyJankyFrames,
                    legacyMaxFrameMs = snap.legacyMaxFrameMs,
                    legacyJankPercent = snap.legacyJankPercent,
                    processes = snap.processes,
                    rxSpeedKbS = snap.rxSpeedKbS, txSpeedKbS = snap.txSpeedKbS,
                    deviceRxBytes = snap.deviceRxBytes, deviceTxBytes = snap.deviceTxBytes,
                    appUidRxBytes = snap.appUidRxBytes, appUidTxBytes = snap.appUidTxBytes,
                    appUidTrafficSampledAtMs = snap.appUidTrafficSampledAtMs, appUidTrafficPartial = snap.appUidTrafficPartial,
                    appUidTrafficSource = snap.appUidTrafficSource, appUidRxSpeedKbS = snap.appUidRxSpeedKbS, appUidTxSpeedKbS = snap.appUidTxSpeedKbS,
                    batteryCurrentMa = snap.batteryCurrentMa, batteryVoltageMv = snap.batteryVoltageMv,
                    batteryPowerMw = snap.batteryPowerMw, batteryTemperatureC = snap.batteryTemperatureC, cpuTemperatureC = snap.cpuTemperatureC,
                    collectionMethod = snap.collectionMethod
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "performance sample failed for stepId=$stepId", e)
            }
        }

        var cancellation: CancellationException? = null
        try {
            // Collect initial performance baseline before any step runs
            collectPerf(stepId = null)
            val runtime = ReplayRuntimeInterpreter(steps, globalVariables + runVariables)
            runtime.run(object : ReplayRuntimeInterpreter.Hooks {
                private var lastExecutionPassed = false
                override fun lastExecutionSucceeded(): Boolean = lastExecutionPassed
                override fun legacySearchPreflightError(): String? =
                    if (adbManager.isLocalConnected) null else context.getString(com.alipay.pi.R.string.record_search_local_adb_required)
                override fun recordDecision(step: TestStep, value: Boolean, completedIterations: Int?) {
                    val event = JsonObject().apply {
                        addProperty("stepId", step.id.take(128))
                        addProperty("stepIdTruncated", step.id.length > 128)
                        addProperty("type", step.toolName)
                        addProperty("decision", value)
                        completedIterations?.let { addProperty("completedIterations", it) }
                    }
                    val size = event.toString().toByteArray(Charsets.UTF_8).size + 1
                    if (controlDecisions.size() >= 256 || size > 48 * 1024 - decisionBytes) decisionsTruncated = true
                    else { controlDecisions.add(event); decisionBytes += size }
                }
                override suspend fun execute(step: TestStep): Boolean {
                    val stepStart = System.currentTimeMillis()
                    val result = try {
                        runStepWithRetry(step, screenshotDir, attemptTrace)
                            .copy(durationMs = System.currentTimeMillis() - stepStart)
                    } catch (cancelled: CancellationException) {
                        val saved = (cancelled as? NamedScreenshotCancelledException)?.result
                        (saved ?: cancelledNamedScreenshotResult(step, 0))
                            ?.copy(durationMs = System.currentTimeMillis() - stepStart)?.let(results::add)
                        throw cancelled
                    } catch (quota: NamedScreenshotQuotaException) {
                        results += quota.result.copy(durationMs = System.currentTimeMillis() - stepStart)
                        throw quota.quota
                    }
                    lastExecutionPassed = result.toolSucceeded ?: (result.status == TestStepResult.STATUS_PASSED)
                    val snapshot = runCatching { gson.toJson(step) }.getOrNull()
                    val bytes = snapshot?.let { gson.toJson(it).toByteArray(Charsets.UTF_8).size }
                    if (snapshot != null && bytes != null && bytes <= 16 * 1024 && bytes <= 64 * 1024 - resolvedSnapshotBytes) {
                        resolvedSnapshotBytes += bytes
                        results += result.copy(resolvedStepJson = snapshot, resolvedStepOmitted = false)
                    } else {
                        results += result.copy(resolvedStepOmitted = true)
                    }
                    collectPerf(stepId = step.id)
                    if (result.status == TestStepResult.STATUS_FAILED) {
                        if (firstError == null) firstError = result.error
                        if (!step.continueOnFailure) aborted = true
                    }
                    return !aborted
                }

                override suspend fun recordInternal(
                    step: TestStep,
                    passed: Boolean,
                    error: String?,
                    observed: String?,
                    executionDurationMs: Long
                ): Boolean {
                    val startedAt = System.currentTimeMillis()
                    val evidence = captureStepEvidence(UUID.randomUUID().toString(), step.id, screenshotDir)
                    val result = TestStepResult(
                        stepId = step.id,
                        toolName = step.toolName,
                        status = if (passed) TestStepResult.STATUS_PASSED else TestStepResult.STATUS_FAILED,
                        screenshotPath = evidence.screenshotPath,
                        uiTreePath = evidence.uiTreePath,
                        durationMs = executionDurationMs + (System.currentTimeMillis() - startedAt).coerceAtLeast(0),
                        error = error,
                        observed = observed
                    )
                    results += result
                    collectPerf(stepId = step.id)
                    if (!passed) {
                        if (firstError == null) firstError = error
                        if (!step.continueOnFailure) aborted = true
                    }
                    return !aborted
                }

                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? {
                    val arguments = JsonObject().apply {
                        locator.forEach { (key, value) ->
                            if (value != null) add(key, gson.toJsonTree(value))
                        }
                    }
                    val result = skillRegistry.executeTool(
                        ToolCall(UUID.randomUUID().toString(), "phone_get_element", arguments)
                    )
                    if (toolFailureMessage(result) != null) return null
                    return runCatching {
                        JsonParser.parseString(result.content).asJsonObject.getAsJsonObject("node")
                            .entrySet().associate { (key, value) -> key to value.asString }
                    }.getOrNull()
                }

                override suspend fun loadParameters(url: String): Map<String, String> =
                    replayRemoteParameterLoader.load(url)
            })
        } catch (cancelled: CancellationException) {
            cancellation = cancelled
            firstError = "Replay cancelled"
            aborted = true
        } catch (runtimeError: Exception) {
            Log.w(TAG, "Runtime replay failed", runtimeError)
            var failure = runtimeError
            val evidence = if (runtimeError is EvidenceQuotaExceededException) {
                StepEvidence(null, null, null)
            } else {
                try {
                    captureStepEvidence(UUID.randomUUID().toString(), "runtime", screenshotDir)
                } catch (quotaError: EvidenceQuotaExceededException) {
                    failure = quotaError
                    StepEvidence(null, null, null)
                }
            }
            val message = failure.message ?: failure.javaClass.simpleName
            results += TestStepResult(
                stepId = "runtime",
                toolName = "solopi_runtime",
                status = TestStepResult.STATUS_FAILED,
                screenshotPath = evidence.screenshotPath,
                uiTreePath = evidence.uiTreePath,
                error = message
            )
            if (firstError == null) firstError = message
            aborted = true
        } finally {
            performanceSession.close()
        }

        return withContext(NonCancellable) {
        // Stop logcat collection and analyze the captured log. If the pid-filtered capture came
        // back empty (the target app's PID changed, or --pid yielded nothing on this device),
        // retry once unfiltered so a flaky filter doesn't silently lose all logcat for the run.
        var logcatPath = logcatCollector.stop()
        var logcatQuotaError = logcatCollector.consumeCaptureError()
        if (cancellation == null && logcatPath == null && logcatQuotaError == null) {
            Log.w(TAG, "logcat pid-filtered capture empty, retrying unfiltered (no --pid)")
            val retryFile = File(context.filesDir, "${EvidenceStorage.LOGCAT_DIR}/${reportId}_all.logcat")
            logcatCollector.start(-1, retryFile)
            // brief settle so the unfiltered reader attaches before the run window closes
            kotlinx.coroutines.delay(300)
            logcatPath = logcatCollector.stop()
            logcatQuotaError = logcatCollector.consumeCaptureError()
        }
        if (logcatQuotaError != null) {
            if (firstError == null) firstError = logcatQuotaError
            aborted = true
            results += TestStepResult(
                stepId = "evidence",
                toolName = "logcat_capture",
                status = TestStepResult.STATUS_FAILED,
                error = logcatQuotaError
            )
        }
        val logcatAnalysis = if (logcatPath != null) {
            try {
                val rawAnalysis = LogcatAnalyzer.analyze(File(logcatPath))
                // Convert to data model for Gson serialization
                LogcatAnalysis(
                    totalLines = rawAnalysis.totalLines,
                    verboseCount = rawAnalysis.verboseCount,
                    debugCount = rawAnalysis.debugCount,
                    infoCount = rawAnalysis.infoCount,
                    warningCount = rawAnalysis.warningCount,
                    errorCount = rawAnalysis.errorCount,
                    fatalCount = rawAnalysis.fatalCount,
                    crashes = rawAnalysis.crashes.map { LogcatCrashEntry(it.exception, it.message, it.timestamp) },
                    anrs = rawAnalysis.anrs,
                    topErrorTags = rawAnalysis.topErrorTags.map { LogcatTagSummary(it.tag, it.count, it.sampleMessage) },
                    topWarningTags = rawAnalysis.topWarningTags.map { LogcatTagSummary(it.tag, it.count, it.sampleMessage) }
                )
            } catch (e: Exception) {
                Log.w(TAG, "Logcat analysis failed", e)
                null
            }
        } else {
            Log.w(TAG, "logcat capture unavailable for report $reportId (no data written)")
            null
        }

        val evidenceManifestPath = try {
            writeEvidenceManifest(
                reportId = reportId,
                runId = runId,
                caseId = caseId,
                screenshotDir = screenshotDir,
                results = results,
                logcatPath = logcatPath,
                runVariables = runVariables
            )
        } catch (error: EvidenceQuotaExceededException) {
            val message = error.message ?: "Test evidence storage quota reached"
            if (firstError == null) firstError = message
            aborted = true
            results += TestStepResult(
                stepId = "evidence",
                toolName = "evidence_manifest",
                status = TestStepResult.STATUS_FAILED,
                error = message
            )
            null
        }
        val status = when {
            aborted -> TestStatus.ABORTED
            results.any { it.status == TestStepResult.STATUS_FAILED } -> TestStatus.FAILED
            else -> TestStatus.PASSED
        }

        testRepository.saveReport(
            caseId = caseId,
            caseName = case.name,
            status = status,
            results = results,
            durationMs = System.currentTimeMillis() - startMs,
            errorMsg = firstError,
            reportId = reportId,
            performanceSnapshots = perfSnapshots,
            logcatPath = logcatPath,
            logcatAnalysis = logcatAnalysis,
            evidenceManifestPath = evidenceManifestPath,
            runId = runId,
            iterationIndex = iterationIndex,
            plannedSteps = rawSteps,
            controlFlowTraceJson = JsonObject().apply {
                add("decisions", controlDecisions)
                addProperty("truncated", decisionsTruncated)
            }.toString(),
            deviceSnapshotJson = deviceSnapshot,
            attemptTraceJson = runCatching { attemptTrace.json() }.getOrNull()
        )

        if (cancellation != null) throw ReplayCancelledWithReport(reportId)
        reportId
        }
    }

    /** Execute one step: invoke its tool via the registry, then evaluate the assertion. */
    /**
     * Run a step, retrying on failure up to [TestStep.maxRetries] times. Retries help with
     * flakiness from animations, content loading, or transient accessibility misses. A passed
     * result short-circuits immediately. The final failure (with the last error/screenshot)
     * is what gets recorded, but the attempt count is noted in the observed field so reports
     * can surface "passed on retry" vs "passed first try".
     */
    private suspend fun runStepWithRetry(step: TestStep, screenshotDir: File, trace: ReplayAttemptTrace): TestStepResult {
        val attempts = step.maxRetries.coerceAtLeast(0) + 1
        var lastResult: TestStepResult = TestStepResult(
            stepId = step.id, toolName = step.toolName,
            status = TestStepResult.STATUS_FAILED, error = "not attempted"
        )
        for (attempt in 1..attempts) {
            val event = runCatching { trace.begin(step, attempt) }.getOrNull()
            lastResult = try {
                runStep(step, screenshotDir).copy(attemptCount = attempt).also { result ->
                    runCatching { trace.finish(event, result.status, result.retryable) }
                }
            } catch (error: CancellationException) {
                runCatching { trace.finish(event, "cancelled") }
                if (error is NamedScreenshotCancelledException) {
                    throw NamedScreenshotCancelledException(error.result.copy(attemptCount = attempt), error)
                }
                throw error
            } catch (error: Exception) {
                runCatching { trace.finish(event, "exception") }
                if (error is NamedScreenshotQuotaException) {
                    throw NamedScreenshotQuotaException(error.quota, error.result.copy(attemptCount = attempt))
                }
                throw error
            }
            if (lastResult.status == TestStepResult.STATUS_PASSED) {
                return if (attempt > 1) {
                    Log.i(TAG, "step ${step.toolName} passed on attempt $attempt/$attempts")
                    lastResult.copy(observed = annotateRetryObservation(lastResult.observed, attempt, attempts))
                } else lastResult
            }
            if (lastResult.retryable == false) return lastResult
            Log.w(TAG, "step ${step.toolName} attempt $attempt/$attempts failed: ${lastResult.error?.take(80)}")
            if (attempt < attempts) delay(step.retryDelayMs)
        }
        return lastResult
    }

    private suspend fun runStep(step: TestStep, screenshotDir: File): TestStepResult {
        val currentDisplay = if (step.recordedDisplay == null) null else runCatching {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                ?: error("Primary display unavailable")
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
            RecordedDisplay(metrics.widthPixels, metrics.heightPixels, display.rotation)
        }.getOrNull()
        val mapped = RecordedDisplayMapper.map(step, currentDisplay).getOrElse { error ->
            val evidence = captureStepEvidence(UUID.randomUUID().toString(), step.id, screenshotDir)
            return TestStepResult(stepId = step.id, toolName = step.toolName, status = TestStepResult.STATUS_FAILED,
                screenshotPath = evidence.screenshotPath, uiTreePath = evidence.uiTreePath,
                error = error.message ?: "Recorded display geometry is invalid", retryable = false)
        }
        val toolCall = buildToolCall(mapped) ?: return TestStepResult(
            stepId = step.id,
            toolName = step.toolName,
            status = TestStepResult.STATUS_FAILED,
            error = "Failed to build tool call"
        )

        val toolResult = try {
            skillRegistry.executeTool(toolCall)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Step ${step.toolName} threw", e)
            val evidence = captureStepEvidence(toolCall.id, step.id, screenshotDir)
            return TestStepResult(
                stepId = step.id,
                toolName = step.toolName,
                status = TestStepResult.STATUS_FAILED,
                screenshotPath = evidence.screenshotPath,
                uiTreePath = evidence.uiTreePath,
                error = "Exception: ${e.message}",
                retryable = if (isNamedScreenshot(step)) false else null
            )
        }

        val toolFailure = toolFailureMessage(toolResult)
        if (toolFailure != null) {
            toolResult.requiredPermission?.let { kotlin.coroutines.coroutineContext[ReplayPermissionRequirement]?.record(it) }
            val evidence = captureStepEvidence(toolCall.id, step.id, screenshotDir)
            return TestStepResult(
                stepId = step.id,
                toolName = step.toolName,
                status = TestStepResult.STATUS_FAILED,
                screenshotPath = evidence.screenshotPath,
                uiTreePath = evidence.uiTreePath,
                error = toolFailure,
                retryable = if (isNamedScreenshot(step) || !isToolRetryable(toolResult)) false else null
            )
        }

        try {
        val evidence = captureStepEvidence(
            toolCall.id,
            step.id,
            screenshotDir,
            screenshotToolResult = toolResult.takeIf { step.toolName == SCREENSHOT_TOOL }
        )

        // Assertion (optional) — a step whose tool succeeded can still fail its assertion.
        val assertion = step.assertion
        if (assertion != null) {
            val verdict = evaluateAssertion(
                assertion, toolResult, step.id,
                screenshotPath = evidence.screenshotPath,
                uiTreeRaw = evidence.uiTreeRaw
            )
            if (!verdict.passed) {
                return TestStepResult(
                    stepId = step.id,
                    toolName = step.toolName,
                    status = TestStepResult.STATUS_FAILED,
                    screenshotPath = verdict.screenshotPath,
                    uiTreePath = evidence.uiTreePath,
                    error = verdict.reason,
                    toolSucceeded = true,
                    observed = if (step.toolName == SCREENSHOT_TOOL && step.arguments.containsKey("legacy_screenshot_name"))
                        legacyScreenshotObservation(toolResult.content) else null,
                    retryable = if (step.toolName in setOf("start_performance_session", "stop_performance_session", "start_screen_recording", "stop_screen_recording") ||
                        (step.toolName == SCREENSHOT_TOOL && step.arguments.containsKey("legacy_screenshot_name"))) false else null
                )
            }
        }

        return TestStepResult(
            stepId = step.id,
            toolName = step.toolName,
            status = TestStepResult.STATUS_PASSED,
            screenshotPath = evidence.screenshotPath,
            uiTreePath = evidence.uiTreePath,
            observed = when {
                step.toolName == SCREENSHOT_TOOL && step.arguments.containsKey("legacy_screenshot_name") ->
                    legacyScreenshotObservation(toolResult.content)
                step.toolName == GENERATED_CODE_TOOL || step.toolName == "get_device_info" -> toolResult.content
                else -> null
            }
        )
        } catch (error: CancellationException) {
            if (isNamedScreenshot(step)) throw NamedScreenshotCancelledException(
                namedScreenshotQuotaResult(step, toolResult.content, "Replay cancelled after screenshot was saved"), error)
            throw error
        } catch (error: Exception) {
            if (error is EvidenceQuotaExceededException) {
                if (isNamedScreenshot(step)) throw NamedScreenshotQuotaException(error,
                    namedScreenshotQuotaResult(step, toolResult.content, error.message))
                throw error
            }
            if (!isNamedScreenshot(step)) throw error
            return TestStepResult(stepId = step.id, toolName = step.toolName,
                status = TestStepResult.STATUS_FAILED, error = error.message ?: error.javaClass.simpleName,
                toolSucceeded = true, observed = legacyScreenshotObservation(toolResult.content), retryable = false)
        }
    }

    private fun buildToolCall(step: TestStep): ToolCall? {
        val args = JsonObject()
        val normalizedArgs = normalizeArgNames(step.toolName, step.arguments)
        normalizedArgs.forEach { (k, v) ->
            when (v) {
                null -> {}
                is String -> args.addProperty(k, v)
                is Number -> args.addProperty(k, v)
                is Boolean -> args.addProperty(k, v)
                else -> args.add(k, gson.toJsonTree(v))
            }
        }
        return ToolCall(id = UUID.randomUUID().toString(), name = step.toolName, arguments = args)
    }

    /**
     * Evaluate a [com.alipay.pi.data.model.TestAssertion]. Local types (element_*, text_*,
     * tool_success) are decided from the UI tree; screenshot_judge asks the LLM via
     * [ScreenshotJudge].
     */
    private suspend fun evaluateAssertion(
        assertion: com.alipay.pi.data.model.TestAssertion,
        priorToolResult: com.alipay.pi.skill.ToolResult,
        stepId: String,
        screenshotPath: String?,
        uiTreeRaw: String?
    ): AssertionVerdict {
        if (assertion.type == "screenshot_judge") {
            val expectation = assertion.params["expectation"]?.toString()
                ?: assertion.params["text"]?.toString() ?: ""
            val dataUri = screenshotPath?.let { screenshotDataUriFromFile(it) }
            if (dataUri == null) {
                Log.w(TAG, "screenshot_judge: dataUri capture failed for step $stepId")
                return AssertionVerdict(
                    passed = false, reason = "screenshot capture failed for judge", screenshotPath = screenshotPath
                )
            }
            Log.i(TAG, "screenshot_judge: calling LLM judge, expectation='$expectation'")
            val v = screenshotJudge.judge(dataUri, expectation)
            Log.i(TAG, "screenshot_judge: verdict passed=${v.passed} reason=${v.reason}")
            return AssertionVerdict(v.passed, v.reason, screenshotPath, v.raw)
        }

        val verdict = TestAssertionEvaluator.evaluate(
            assertion = assertion,
            uiTreeRaw = uiTreeRaw,
            priorToolErrored = priorToolResult.isError,
            priorToolContent = priorToolResult.content
        )
        return AssertionVerdict(verdict.passed, verdict.reason, screenshotPath, verdict.observed)
    }

    private data class StepEvidence(
        val screenshotPath: String?,
        val uiTreePath: String?,
        val uiTreeRaw: String?
    )

    private suspend fun captureStepEvidence(
        callId: String,
        stepId: String,
        dir: File,
        screenshotToolResult: com.alipay.pi.skill.ToolResult? = null
    ): StepEvidence {
        val evidenceId = UUID.randomUUID().toString()
        val screenshot = screenshotToolResult?.let { persistScreenshotResult(it, stepId, evidenceId, dir) }
            ?: captureScreenshot(callId, stepId, evidenceId, dir)
        val uiTree = queryUiTreeWithRetry()
        val uiTreePath = uiTree?.let {
            runCatching {
                File(dir, "$evidenceId.ui.json").also { file -> evidenceStorage.writeText(file, it) }.absolutePath
            }.onFailure { e -> Log.w(TAG, "UI tree persist failed for step $stepId", e) }
                .getOrElse { error ->
                    if (error is EvidenceQuotaExceededException) throw error
                    null
                }
        }
        return StepEvidence(screenshot, uiTreePath, uiTree)
    }

    private suspend fun queryUiTreeWithRetry(): String? {
        repeat(3) { attempt ->
            val call = ToolCall(UUID.randomUUID().toString(), "phone_get_ui_tree", JsonObject())
            val content = try {
                skillRegistry.executeTool(call)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
                ?.takeUnless { it.isError }?.content
            if (!content.isNullOrBlank()) return content
            if (attempt < 2) delay(250L * (attempt + 1))
        }
        return null
    }

    private fun screenshotDataUriFromFile(path: String): String? = runCatching {
        val file = File(path)
        val mediaType = when (file.extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "image/png"
        }
        "$mediaType;base64,${Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)}"
    }.getOrNull()

    /** Capture a screenshot via the phone_screenshot tool and persist it. Returns the file path or null. */
    private suspend fun captureScreenshot(callId: String, stepId: String, evidenceId: String, dir: File): String? {
        return try {
            val call = ToolCall(id = callId, name = SCREENSHOT_TOOL, arguments = JsonObject())
            val r = skillRegistry.executeTool(call)
            persistScreenshotResult(r, stepId, evidenceId, dir)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (e is EvidenceQuotaExceededException) throw e
            Log.w(TAG, "captureScreenshot failed for step $stepId", e)
            null
        }
    }

    private fun persistScreenshotResult(
        result: com.alipay.pi.skill.ToolResult,
        stepId: String,
        evidenceId: String,
        dir: File
    ): String? {
        return try {
            Log.i(
                TAG,
                "screenshot tool result for step $stepId: isError=${result.isError}, " +
                    "contentLen=${result.content.length}"
            )
            if (result.isError) return null
            val obj = JsonParser.parseString(result.content).asJsonObject
            val success = obj.get("success")?.asBoolean ?: true
            val msg = obj.get("message")?.asString ?: run {
                Log.w(TAG, "screenshot result has no 'message' field for step $stepId")
                return null
            }
            val b64 = msg.substringAfter(BASE64_MARKER, "")
            if (b64.isBlank()) {
                Log.w(TAG, "screenshot message is not a data URI (success=$success) for step $stepId")
                return null
            }
            val mediaType = msg.substringAfter(DATA_URI_PREFIX, "").substringBefore(';').lowercase()
            val extension = when (mediaType) {
                "jpeg", "jpg" -> "jpg"
                "png" -> "png"
                "webp" -> "webp"
                else -> "img"
            }
            val file = File(dir, "$evidenceId.$extension")
            evidenceStorage.writeBytes(file, Base64.decode(b64, Base64.NO_WRAP))
            Log.i(TAG, "screenshot saved for step $stepId at ${file.absolutePath}")
            file.absolutePath
        } catch (e: Exception) {
            if (e is EvidenceQuotaExceededException) throw e
            Log.w(TAG, "persistScreenshotResult failed for step $stepId (${e.javaClass.simpleName})")
            null
        }
    }

    private suspend fun postProcessRun(
        runId: String,
        reports: List<com.alipay.pi.data.db.TestReportEntity>,
        aggregateLogcatPath: String?
    ) {
        testRepository.updateRunPostProcessStatus(runId, PostProcessStatus.RUNNING)
        var degraded = false
        val completed = withTimeoutOrNull(POST_PROCESS_TIMEOUT_MS) {
            if (aggregateLogcatPath != null) {
                val cacheKey = postProcessSummaryCache.keyFor(File(aggregateLogcatPath))
                val cachedSummary = cacheKey?.let { postProcessSummaryCache.get(it) }
                val summary = if (cachedSummary != null) {
                    Log.i(TAG, "Run logcat summary cache hit for $runId")
                    cachedSummary
                } else {
                    val result = withTimeoutOrNull(A2A_TASK_TIMEOUT_MS) {
                        a2aRegistry.sendTask(
                            receiverId = A2ARole.LOGCAT_ANALYZER,
                            senderId = A2ARole.DISPATCHER,
                            intent = "analyze_logcat_run",
                            payload = JsonObject().apply { addProperty("runId", runId) }
                        )
                    }
                    result?.data?.get("summary")?.takeIf { it.isJsonPrimitive }?.asString
                }
                if (summary != null) {
                    testRepository.updateRunLogcatSummary(runId, summary)
                    if (cachedSummary == null && cacheKey != null) {
                        postProcessSummaryCache.put(cacheKey, summary)
                    }
                } else {
                    degraded = true
                    Log.w(TAG, "Run logcat summary unavailable or timed out for $runId")
                }
            }

            reports.filter { it.status == TestStatus.FAILED || it.status == TestStatus.ABORTED }
                .forEach { report ->
                    val assertResult = withTimeoutOrNull(A2A_TASK_TIMEOUT_MS) {
                        a2aRegistry.sendTask(
                            receiverId = A2ARole.ASSERTOR,
                            senderId = A2ARole.DISPATCHER,
                            intent = "rejudge_report",
                            payload = JsonObject().apply {
                                addProperty("reportId", report.id)
                                addProperty("caseId", report.caseId)
                            }
                        )
                    }
                    if (assertResult?.success != true) {
                        degraded = true
                        Log.w(TAG, "Assertor unavailable or timed out for report ${report.id}")
                    }

                    val correctResult = withTimeoutOrNull(A2A_TASK_TIMEOUT_MS) {
                        a2aRegistry.sendTask(
                            receiverId = A2ARole.CORRECTOR,
                            senderId = A2ARole.DISPATCHER,
                            intent = "auto_fix",
                            payload = JsonObject().apply {
                                addProperty("caseId", report.caseId)
                                addProperty("reportId", report.id)
                                addProperty("error", report.errorMsg ?: "")
                            }
                        )
                    }
                    if (correctResult?.success != true) {
                        degraded = true
                        Log.w(TAG, "Corrector unavailable or timed out for report ${report.id}")
                    }
                }
        }
        val finalStatus = when {
            completed == null -> PostProcessStatus.TIMED_OUT
            degraded -> PostProcessStatus.DEGRADED
            else -> PostProcessStatus.COMPLETED
        }
        testRepository.updateRunPostProcessStatus(runId, finalStatus)
        if (completed == null) Log.w(TAG, "Run post-processing timed out after ${POST_PROCESS_TIMEOUT_MS}ms: $runId")
    }

    private fun writeEvidenceManifest(
        reportId: String,
        runId: String,
        caseId: String,
        screenshotDir: File,
        results: List<TestStepResult>,
        logcatPath: String?,
        runVariables: Map<String, String>
    ): String? = try {
        val manifest = JsonObject().apply {
            addProperty("schemaVersion", 1)
            addProperty("reportId", reportId)
            addProperty("runId", runId)
            addProperty("caseId", caseId)
            addProperty("createdAt", System.currentTimeMillis())
            if (runVariables.isNotEmpty()) add("parameters", gson.toJsonTree(runVariables))
            logcatPath?.let { addProperty("logcatPath", it) }
            add("steps", com.google.gson.JsonArray().apply {
                results.forEach { result ->
                    add(JsonObject().apply {
                        addProperty("stepId", result.stepId)
                        addProperty("toolName", result.toolName)
                        addProperty("status", result.status)
                        result.screenshotPath?.let { addProperty("screenshotPath", it) }
                        result.uiTreePath?.let { addProperty("uiTreePath", it) }
                    })
                }
            })
        }
        File(screenshotDir, "evidence.json").also {
            evidenceStorage.writeText(it, gson.toJson(manifest))
        }.absolutePath
    } catch (error: EvidenceQuotaExceededException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, "Evidence manifest write failed for $reportId", error)
        null
    }

    // ========================================================================
    // Recording — derive a test case from a conversation's persisted tool calls
    // ========================================================================

    /**
     * Build a [TestStep] list from the tool calls recorded in an Agent conversation and
     * save it as a new test case. Only phone automation tool calls are captured (assertion
     * tools and metadata tools are skipped). Returns the new caseId.
     */
    suspend fun recordFromConversation(
        conversationId: String,
        name: String,
        intent: String,
        targetPackage: String? = null
    ): String? {
        val messages = conversationRepository.getMessages(conversationId)
        val steps = mutableListOf<TestStep>()
        val seenToolCallIds = mutableSetOf<String>()

        for (msg in messages) {
            val toolCalls = msg.toolCalls ?: continue
            for (tc in toolCalls) {
                if (!seenToolCallIds.add(tc.id)) continue
                if (!isRecordableTool(tc.function.name)) continue
                steps += TestStep(
                    toolName = tc.function.name,
                    arguments = parseArguments(tc.function.arguments),
                    expected = null
                )
            }
        }
        if (steps.isEmpty()) {
            Log.w(TAG, "No recordable tool calls in conversation $conversationId")
            return null
        }
        return testRepository.saveCase(
            name = name,
            intent = intent,
            steps = steps,
            targetPackage = targetPackage,
            source = TestCaseSource.RECORDED
        )
    }

    private fun isRecordableTool(name: String): Boolean {
        // Phone automation tools are the actionable steps worth replaying.
        // Skip introspection / status tools that have no durable side effect.
        return name.startsWith("phone_") &&
            name !in setOf("phone_screenshot", "phone_get_ui_tree", "phone_adb_status", "phone_adb_connect", "phone_adb_disconnect", "phone_adb_pair", "phone_list_apps", "check_accessibility_status")
    }

    private fun parseArguments(argsJson: String): Map<String, Any?> {
        if (argsJson.isBlank()) return emptyMap()
        return try {
            val type = object : TypeToken<Map<String, Any?>>() {}.type
            gson.fromJson(argsJson, type) ?: emptyMap()
        } catch (e: Exception) {
            Log.w(TAG, "parseArguments failed: $argsJson", e)
            emptyMap()
        }
    }

    private fun parseGlobalVariables(json: String): Map<String, String> {
        val parsed = GlobalReplayParameters.parse(json)
        if (!parsed.isSuccess) Log.w(TAG, "Ignoring invalid SoloPi globalSettings JSON: ${parsed.error}")
        return parsed.parameters
    }

    /**
     * Normalize argument names that the LLM commonly mis-names when recording test steps.
     * The skill implementations use canonical names (e.g. `uri` for phone_open_scheme), but
     * the LLM may have used aliases (`scheme`, `url`, etc.) when originally calling the tool.
     * This ensures replays work regardless of which name the LLM chose.
     */
    private fun normalizeArgNames(toolName: String, args: Map<String, Any?>): Map<String, Any?> {
        val mapping = ARG_ALIASES[toolName]
        val result = args.toMutableMap()
        if (mapping != null) {
            for ((alias, canonical) in mapping) {
                if (alias in result && canonical !in result) {
                    val conversionKey = "$toolName:$alias"
                    val converted = ARG_CONVERSIONS[conversionKey]?.invoke(result[alias])
                    result[canonical] = converted ?: result.remove(alias)!!
                }
            }
        }
        return result
    }

    companion object {
        private const val TAG = "TestExecutionEngine"
        private const val SCREENSHOT_TOOL = "phone_screenshot"
        private const val GENERATED_CODE_TOOL = "phone_generate_barcode"
        private const val DATA_URI_PREFIX = "data:image/"
        private const val BASE64_MARKER = ";base64,"
        private const val POST_PROCESS_TIMEOUT_MS = 45_000L
        private const val A2A_TASK_TIMEOUT_MS = 15_000L

        internal fun isNamedScreenshot(step: TestStep): Boolean =
            step.toolName == SCREENSHOT_TOOL && step.arguments.containsKey("legacy_screenshot_name")

        internal fun namedScreenshotQuotaResult(step: TestStep, content: String, message: String?): TestStepResult =
            TestStepResult(stepId = step.id, toolName = step.toolName, status = TestStepResult.STATUS_FAILED,
                error = message, toolSucceeded = true, observed = legacyScreenshotObservation(content), retryable = false)

        internal fun cancelledNamedScreenshotResult(step: TestStep, durationMs: Long): TestStepResult? {
            if (!isNamedScreenshot(step)) return null
            return TestStepResult(stepId = step.id, toolName = step.toolName, status = TestStepResult.STATUS_FAILED,
                durationMs = durationMs, error = "Screenshot save status unconfirmed after cancellation", retryable = false)
        }

        private val PACKAGE_SCOPED_TOOLS = setOf(
            "phone_force_stop_app",
            "phone_reload_app",
            "phone_clear_app_data"
        )

        internal fun toolFailureMessage(result: com.alipay.pi.skill.ToolResult): String? {
            if (result.isError) return result.content
            return runCatching {
                val json = JsonParser.parseString(result.content).asJsonObject
                if (json.has("success") && !json.get("success").asBoolean) {
                    json.get("message")?.asString ?: result.content
                } else {
                    null
                }
            }.getOrNull()
        }

        internal fun isToolRetryable(result: com.alipay.pi.skill.ToolResult): Boolean = runCatching {
            val value = JsonParser.parseString(result.content).asJsonObject.get("retryable")
            value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isBoolean || value.asBoolean
        }.getOrDefault(true)

        internal fun legacyScreenshotObservation(content: String): String? = runCatching {
            val json = JsonParser.parseString(content).asJsonObject
            val output = json.get("legacy_screenshot_output")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                ?.takeIf { it.isNotBlank() } ?: return null
            JsonObject().apply { addProperty("legacy_screenshot_output", output) }.toString()
        }.getOrNull()

        internal fun annotateRetryObservation(observed: String?, attempt: Int, attempts: Int): String {
            val message = "passed on attempt $attempt/$attempts"
            if (observed.isNullOrBlank()) return message
            val parsed = runCatching { JsonParser.parseString(observed) }.getOrNull()
            if (parsed?.isJsonObject != true) return "$observed; $message"
            return parsed.asJsonObject.deepCopy().apply {
                add("retry", JsonObject().apply {
                    addProperty("passed_on_attempt", attempt)
                    addProperty("attempts_allowed", attempts)
                })
            }.toString()
        }

        /** Argument name aliases per tool: alias -> canonical name. */
        private val ARG_ALIASES = mapOf(
            "phone_open_scheme" to mapOf(
                "scheme" to "uri",
                "url" to "uri"
            ),
            "phone_open_app" to mapOf(
                "package" to "package_name",
                "app" to "package_name"
            ),
            "phone_click" to mapOf(
                "pos_x" to "x",
                "pos_y" to "y"
            ),
            "phone_input_text" to mapOf(
                "value" to "text",
                "content" to "text"
            ),
            "phone_click_element" to mapOf(
                "resourceId" to "resource_id",
                "contentDesc" to "desc",
                "text_content" to "text"
            )
        )

        /**
         * Argument value conversions per tool: when an alias key is present and the canonical
         * key is absent, convert the value (e.g. durationMs=3000 -> seconds=3.0).
         * Key format: "toolName:aliasName" -> lambda that converts the alias value.
         */
        private val ARG_CONVERSIONS = mapOf<String, (Any?) -> Any?>(
            // phone_wait: durationMs (milliseconds) -> seconds (float)
            "phone_wait:durationMs" to { v ->
                when (v) {
                    is Number -> v.toDouble() / 1000.0
                    else -> 1.0
                }
            },
            "phone_wait:duration" to { v ->
                when (v) {
                    is Number -> v.toDouble() / 1000.0  // duration was also in ms
                    else -> 1.0
                }
            }
        )
    }

    private class NamedScreenshotQuotaException(val quota: EvidenceQuotaExceededException, val result: TestStepResult) :
        Exception(quota.message, quota)

    private class NamedScreenshotCancelledException(val result: TestStepResult, cause: CancellationException) :
        CancellationException(cause.message) {
        init { initCause(cause) }
    }

    private data class AssertionVerdict(
        val passed: Boolean,
        val reason: String?,
        val screenshotPath: String?,
        val observed: String? = null
    )
}
