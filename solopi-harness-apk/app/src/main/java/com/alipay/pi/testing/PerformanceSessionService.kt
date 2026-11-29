package com.alipay.pi.testing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.alipay.pi.R
import com.alipay.pi.data.db.PerformanceSessionEntity
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.repository.PerformanceSessionRepository
import com.alipay.pi.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

internal fun performanceSessionExit(stopRequested: Boolean): Pair<String, String?> =
    if (stopRequested) PerformanceSessionStatus.COMPLETED to null
    else PerformanceSessionStatus.INTERRUPTED to "Collection service was interrupted"

internal fun performanceSamplingDelay(intervalMs: Long, elapsedMs: Long): Long =
    (intervalMs - elapsedMs.coerceAtLeast(0)).coerceAtLeast(0)

internal fun performanceFailureMessage(existing: String?, next: String): String =
    if (existing.isNullOrBlank()) next else "$existing; $next"

internal fun closePerformanceResources(resources: Iterable<java.io.Closeable>): Exception? {
    var failure: Exception? = null
    for (resource in resources) {
        try {
            resource.close()
        } catch (error: Exception) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
    }
    return failure
}

@AndroidEntryPoint
class PerformanceSessionService : Service() {
    companion object {
        private const val TAG = "PerformanceSessionService"
        private const val CHANNEL_ID = "performance_session_channel"
        private const val NOTIFICATION_ID = 4001
        private const val ACTION_START = "com.alipay.pi.performance.START"
        private const val ACTION_STOP = "com.alipay.pi.performance.STOP"
        private const val ACTION_SHOW_OVERLAY = "com.alipay.pi.performance.SHOW_OVERLAY"
        private const val ACTION_START_PREVIEW = "com.alipay.pi.performance.START_PREVIEW"
        private const val ACTION_BEGIN_RECORDING = "com.alipay.pi.performance.BEGIN_RECORDING"
        private const val ACTION_END_PREVIEW = "com.alipay.pi.performance.END_PREVIEW"
        private const val ACTION_SHOW_PREVIEW = "com.alipay.pi.performance.SHOW_PREVIEW"
        private const val EXTRA_SESSION_ID = "session_id"
        private const val EXTRA_SESSION_NAME = "session_name"
        private const val EXTRA_TARGET_PACKAGE = "target_package"
        private const val EXTRA_INTERVAL_MS = "interval_ms"
        private const val EXTRA_ITEMS = "items"
        private const val EXTRA_OVERLAY = "overlay"
        private const val EXTRA_WORKFLOW_MODE = "workflow_mode"
        private const val EXTRA_SAMPLING_POLICY = "sampling_policy"

        fun start(
            context: Context,
            sessionId: String,
            sessionName: String,
            targetPackage: String,
            intervalMs: Long,
            items: Set<String> = PerformanceMetrics.all.toSet(),
            showOverlay: Boolean = false,
            workflowMode: String = "normal",
            samplingPolicy: String = if (workflowMode == "legacy_per_metric") "legacy_per_metric" else "snapshot"
        ) {
            val intent = collectionIntent(context, ACTION_START, sessionId, sessionName, targetPackage, intervalMs, items)
                .putExtra(EXTRA_OVERLAY, showOverlay)
                .putExtra(EXTRA_WORKFLOW_MODE, workflowMode)
                .putExtra(EXTRA_SAMPLING_POLICY, samplingPolicy)
            context.startForegroundService(intent)
        }

        fun stop(context: Context, sessionId: String? = null) = send(context, ACTION_STOP, sessionId)

        fun showOverlay(context: Context, sessionId: String) = send(context, ACTION_SHOW_OVERLAY, sessionId)

        fun startPreview(
            context: Context,
            id: String,
            name: String,
            targetPackage: String,
            intervalMs: Long,
            items: Set<String>
        ) = context.startForegroundService(
            collectionIntent(context, ACTION_START_PREVIEW, id, name, targetPackage, intervalMs, items)
        )

        fun beginPreviewRecording(context: Context, id: String) = send(context, ACTION_BEGIN_RECORDING, id)
        fun endPreview(context: Context, id: String) = send(context, ACTION_END_PREVIEW, id)
        fun showPreview(context: Context, id: String) = send(context, ACTION_SHOW_PREVIEW, id)

        private fun send(context: Context, action: String, id: String?) {
            context.startForegroundService(Intent(context, PerformanceSessionService::class.java)
                .setAction(action).putExtra(EXTRA_SESSION_ID, id))
        }

        private fun collectionIntent(
            context: Context,
            action: String,
            id: String,
            name: String,
            targetPackage: String,
            intervalMs: Long,
            items: Set<String>
        ) = Intent(context, PerformanceSessionService::class.java).setAction(action)
            .putExtra(EXTRA_SESSION_ID, id)
            .putExtra(EXTRA_SESSION_NAME, name)
            .putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
            .putExtra(EXTRA_INTERVAL_MS, intervalMs.coerceIn(1_000L, 30_000L))
            .putExtra(EXTRA_ITEMS, items.joinToString(","))
    }

    @Inject lateinit var collector: PerformanceCollector
    @Inject lateinit var repository: PerformanceSessionRepository
    @Inject lateinit var responseTimeTracker: ResponseTimeTracker
    @Inject lateinit var operationGate: TestOperationGate
    @Inject lateinit var previewStatus: PerformancePreviewStatus
    @Inject lateinit var stressController: PerformanceStressController

    private class Preview(
        val id: String,
        val name: String,
        val targetPackage: String,
        val intervalMs: Long,
        val items: Set<String>
    ) {
        var phase = PerformancePreviewPhase.STARTING
        var job: Job? = null
        lateinit var overlay: PerformanceOverlay
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var initialization: Deferred<Unit>
    private var samplingJob: Job? = null
    @Volatile private var activeSessionId: String? = null
    private var activeOverlay: PerformanceOverlay? = null
    private var preview: Preview? = null
    private var destroying = false
    private val metricCommitGates = PerformanceMetricCommitGates()
    private var pendingRejections = 0
    @Volatile private var stopRequested = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        initialization = scope.async {
            repository.recoverInterruptedOnStartup()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_SESSION_ID)
        startForegroundCompat(buildNotification(preview?.let { getString(it.phase.label) }
            ?: if (activeSessionId == null) "正在准备性能采集" else "性能采集中"))
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> handleStop(id)
            ACTION_START_PREVIEW -> handleStartPreview(intent)
            ACTION_BEGIN_RECORDING -> beginPreviewRecording(id)
            ACTION_END_PREVIEW -> endPreview(id)
            ACTION_SHOW_PREVIEW -> {
                preview?.takeIf { it.id == id }?.let { showOverlay(it.overlay) }
                stopWhenIdle()
            }
            ACTION_SHOW_OVERLAY -> {
                if (activeSessionId != null && activeSessionId == id && !stopRequested) showOverlay(activeOverlay)
                stopWhenIdle()
            }
            else -> stopWhenIdle()
        }
        return START_NOT_STICKY
    }

    private fun showOverlay(overlay: PerformanceOverlay?) {
        try {
            overlay?.show()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to show performance overlay", e)
            Toast.makeText(this, R.string.perf_overlay_show_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun handleStartPreview(intent: Intent) {
        val id = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        val target = intent.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty()
        if (preview != null) return
        val items = runCatching { selectedItems(intent, target) }.getOrNull()
        val error = when {
            id.isBlank() || (target != PerformanceMetrics.DEVICE_TARGET &&
                (!PACKAGE_NAME.matches(target) || packageManager.getLaunchIntentForPackage(target) == null)) ->
                R.string.perf_error_invalid_target
            items == null -> R.string.perf_select_metric
            !Settings.canDrawOverlays(this) -> R.string.perf_overlay_permission_required
            activeSessionId != null || !operationGate.tryStartPerformance() -> R.string.perf_live_busy
            else -> null
        }
        if (error != null) {
            previewStatus.update(PerformancePreviewState(id, target, null, error = error))
            stopWhenIdle()
            return
        }
        val run = Preview(id, intent.getStringExtra(EXTRA_SESSION_NAME).orEmpty().ifBlank { target },
            target, intent.getLongExtra(EXTRA_INTERVAL_MS, 3_000L).coerceIn(1_000L, 30_000L), requireNotNull(items))
        run.overlay = PerformanceOverlay(this, deviceScope = target == PerformanceMetrics.DEVICE_TARGET) { metric ->
            if (preview === run) {
                when (run.phase) {
                    PerformancePreviewPhase.OBSERVING -> scope.launch {
                        metricCommitGates.withMetric(metric) {
                            withContext(Dispatchers.Main) {
                                if (preview === run && run.phase == PerformancePreviewPhase.OBSERVING) run.overlay.reset(metric)
                            }
                        }
                    }
                    PerformancePreviewPhase.RECORDING -> activeSessionId?.let { requestReset(it, metric) }
                    else -> Unit
                }
            }
        }.also { it.attachStressControls(stressController) }
        preview = run
        publishPreview(run, PerformancePreviewPhase.STARTING)
        try {
            run.overlay.show()
            activeOverlay = run.overlay
            observePreview(run)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start performance preview", e)
            releasePreview(run, R.string.perf_overlay_show_failed)
        }
    }

    private fun observePreview(run: Preview) {
        run.overlay.clearSamples(run.items)
        publishPreview(run, PerformancePreviewPhase.OBSERVING)
        val minFrameNs = System.nanoTime()
        val minEventTime = SystemClock.uptimeMillis()
        run.job = scope.launch {
            var sampler: PerformanceCollector.SamplingSession? = null
            var trackingResponse = false
            var failed = false
            try {
                initialization.await()
                if ("Response" in run.items) {
                    responseTimeTracker.start(run.id, run.targetPackage, minEventTimeMs = minEventTime)
                    trackingResponse = true
                }
                val session = collector.newSession().also { sampler = it }
                sampleAtInterval(run.intervalMs) {
                    metricCommitGates.withSnapshot {
                        val snapshot = session.sample(run.targetPackage, items = run.items,
                            minFrameStartNs = minFrameNs, includeForegroundProcess = true)
                        val response = if (trackingResponse)
                            responseTimeTracker.drainCompleted(run.id, SystemClock.uptimeMillis()).lastOrNull() else null
                        withContext(Dispatchers.Main) {
                            if (preview === run && run.phase == PerformancePreviewPhase.OBSERVING) {
                                run.overlay.update(snapshot, run.items)
                                if (response != null) run.overlay.updateResponse(response, run.items, false)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                Log.w(TAG, "Performance preview sampling failed", e)
            } finally {
                val closeFailure = closePerformanceResources(listOfNotNull(sampler))
                if (trackingResponse) responseTimeTracker.stop(run.id)
                if (failed || closeFailure != null) {
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (preview === run && activeSessionId == null) {
                            releasePreview(run, R.string.perf_preview_failed)
                        }
                    }
                }
            }
        }
    }

    private fun beginPreviewRecording(id: String?) {
        val run = preview?.takeIf { it.id == id && it.phase == PerformancePreviewPhase.OBSERVING }
            ?: return stopWhenIdle()
        publishPreview(run, PerformancePreviewPhase.STARTING_RECORDING)
        scope.launch(Dispatchers.Main.immediate) {
            run.job?.cancelAndJoin()
            if (preview !== run || destroying) return@launch
            run.job = null
            val sessionId = UUID.randomUUID().toString()
            run.overlay.clearSamples(run.items)
            handleStart(collectionIntent(this@PerformanceSessionService, ACTION_START, sessionId, run.name,
                run.targetPackage, run.intervalMs, run.items), run)
        }
    }

    private fun endPreview(id: String?) {
        val run = preview?.takeIf { it.id == id && it.phase == PerformancePreviewPhase.OBSERVING }
            ?: return stopWhenIdle()
        publishPreview(run, PerformancePreviewPhase.ENDING)
        scope.launch(Dispatchers.Main.immediate) {
            run.job?.cancelAndJoin()
            releasePreview(run)
        }
    }

    private fun releasePreview(run: Preview, error: Int? = null) {
        if (preview !== run) return
        preview = null
        run.overlay.hide()
        if (activeOverlay === run.overlay) activeOverlay = null
        operationGate.finishPerformance()
        previewStatus.update(PerformancePreviewState(run.id, run.targetPackage, null, error = error))
        if (error != null) Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
        if (!destroying) stopWhenIdle()
    }

    private fun publishPreview(run: Preview, phase: PerformancePreviewPhase) {
        run.phase = phase
        val sessionId = activeSessionId
        previewStatus.update(PerformancePreviewState(run.id, run.targetPackage, phase, sessionId))
        run.overlay.setPreviewControls(
            getString(R.string.perf_preview_target_phase, getString(phase.label), targetLabel(run.targetPackage)),
            when (phase) {
                PerformancePreviewPhase.OBSERVING -> R.string.perf_preview_begin_record to { beginPreviewRecording(run.id) }
                PerformancePreviewPhase.RECORDING -> R.string.perf_preview_stop_record to {
                    if (preview === run && sessionId != null) handleStop(sessionId)
                }
                else -> null
            },
            if (phase == PerformancePreviewPhase.OBSERVING) { { endPreview(run.id) } } else null
        )
        updateNotification(getString(phase.label))
    }

    private fun targetLabel(target: String): String =
        if (target == PerformanceMetrics.DEVICE_TARGET) getString(R.string.perf_device_target) else target

    private fun selectedItems(intent: Intent, target: String): Set<String> =
        PerformanceMetrics.parse(intent.getStringExtra(EXTRA_ITEMS)).intersect(PerformanceMetrics.availableFor(target)).also {
            require(it.isNotEmpty()) { "At least one performance item is required" }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun handleStart(intent: Intent, origin: Preview? = null) {
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        val name = intent.getStringExtra(EXTRA_SESSION_NAME).orEmpty().ifBlank { "性能会话" }
        val targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty()
        val intervalMs = intent.getLongExtra(EXTRA_INTERVAL_MS, 3_000L).coerceIn(1_000L, 30_000L)
        val selectedItems = runCatching { selectedItems(intent, targetPackage) }
        val showOverlay = intent.getBooleanExtra(EXTRA_OVERLAY, false)
        val workflowMode = intent.getStringExtra(EXTRA_WORKFLOW_MODE) ?: "normal"
        val samplingPolicy = intent.getStringExtra(EXTRA_SAMPLING_POLICY)
            ?: if (workflowMode == "legacy_per_metric") "legacy_per_metric" else "snapshot"
        if (activeSessionId != null || (preview != null && origin == null)) {
            val previewActive = preview != null
            updateNotification(preview?.let { getString(it.phase.label) } ?: "性能采集中")
            if (sessionId == activeSessionId) return
            pendingRejections++
            scope.launch {
                try {
                    initialization.await()
                    if (sessionId.isNotBlank()) {
                        repository.createSession(
                            PerformanceSessionEntity(
                                id = sessionId,
                                name = name,
                                targetPackage = targetPackage,
                                status = PerformanceSessionStatus.FAILED,
                                sampleIntervalMs = intervalMs,
                                endedAt = System.currentTimeMillis(),
                                errorMsg = if (previewActive) "Performance preview is already running"
                                    else "Another performance session is already running"
                            )
                        )
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        pendingRejections--
                        stopWhenIdle()
                    }
                }
            }
            return
        }
        if (sessionId.isBlank() || (targetPackage != PerformanceMetrics.DEVICE_TARGET && !PACKAGE_NAME.matches(targetPackage)) ||
            selectedItems.isFailure) {
            pendingRejections++
            scope.launch {
                try {
                    initialization.await()
                    if (sessionId.isNotBlank()) {
                        repository.createSession(
                            PerformanceSessionEntity(
                                id = sessionId,
                                name = name,
                                targetPackage = targetPackage,
                                status = PerformanceSessionStatus.FAILED,
                                sampleIntervalMs = intervalMs,
                                endedAt = System.currentTimeMillis(),
                                errorMsg = selectedItems.exceptionOrNull()?.message ?: "Invalid target package"
                            )
                        )
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        pendingRejections--
                        stopWhenIdle()
                    }
                }
            }
            return
        }

        if (origin == null && !operationGate.tryStartPerformance()) {
            pendingRejections++
            scope.launch {
                try {
                    initialization.await()
                    repository.createSession(PerformanceSessionEntity(
                        id = sessionId, name = name, targetPackage = targetPackage,
                        status = PerformanceSessionStatus.FAILED, sampleIntervalMs = intervalMs,
                        endedAt = System.currentTimeMillis(), errorMsg = "Performance history deletion is active"
                    ))
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) { pendingRejections--; stopWhenIdle() }
                }
            }
            return
        }
        activeSessionId = sessionId
        stopRequested = false
        val jobAssigned = CompletableDeferred<Unit>()
        samplingJob = scope.launch(start = CoroutineStart.ATOMIC) {
            var terminalStatus = PerformanceSessionStatus.INTERRUPTED
            var terminalError: String? = "Collection stopped unexpectedly"
            var sessionCreated = false
            var overlay: PerformanceOverlay? = null
            var trackingResponse = false
            var samplingSession: PerformanceCollector.SamplingSession? = null
            val metricSessions = mutableMapOf<String, PerformanceCollector.SamplingSession>()
            try {
                jobAssigned.await()
                initialization.await()
                val items = selectedItems.getOrThrow()
                withContext(NonCancellable + Dispatchers.Main) {
                    val instance = origin?.overlay
                        ?: PerformanceOverlay(this@PerformanceSessionService,
                            deviceScope = targetPackage == PerformanceMetrics.DEVICE_TARGET) { metric -> requestReset(sessionId, metric) }
                            .also { if (workflowMode == "normal") it.attachStressControls(stressController) }
                    overlay = instance
                    activeOverlay = instance
                    if (showOverlay) instance.show()
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val startedAt = System.currentTimeMillis()
                val minFrameNs = System.nanoTime().takeIf { origin != null }
                val minEventTime = if (origin != null) SystemClock.uptimeMillis() else Long.MIN_VALUE
                repository.createSession(
                    PerformanceSessionEntity(
                        id = sessionId,
                        name = name,
                        targetPackage = targetPackage,
                        sampleIntervalMs = intervalMs,
                        selectedItems = items.joinToString(","),
                        workflowMode = workflowMode,
                        startedAt = startedAt,
                        responseTrackingAvailableAtStart =
                            com.alipay.pi.service.accessibility.AccessibilityCoreService.isRunning()
                    )
                )
                sessionCreated = true
                if ("Response" in items) {
                    responseTimeTracker.start(sessionId, targetPackage, minEventTimeMs = minEventTime)
                    if (stopRequested) responseTimeTracker.closeToNewEvents(sessionId)
                    trackingResponse = true
                    withContext(Dispatchers.Main) { overlay?.updateResponse(null, items, samplingPolicy == "legacy_per_metric") }
                }
                if (origin != null) withContext(Dispatchers.Main) {
                    publishPreview(origin, PerformancePreviewPhase.RECORDING)
                }
                var count = 0
                if (samplingPolicy == "legacy_per_metric") {
                    items.filterNot { it == "Response" }.forEach { metricSessions[it] = collector.newSession() }
                    val schedule = LegacyMetricSchedule(LegacyMetricSchedule.intervals(Build.VERSION.SDK_INT))
                    runLegacyMetricSampling(items, schedule, { android.os.SystemClock.elapsedRealtime() }) { metric ->
                        if (metric == "Response") {
                            withContext(NonCancellable) {
                                val events = responseTimeTracker.drainCompleted(sessionId, android.os.SystemClock.uptimeMillis())
                                try { repository.appendResponseEvents(events) }
                                catch (e: Exception) { responseTimeTracker.restoreCompleted(sessionId, events); throw e }
                                if (events.isNotEmpty()) withContext(Dispatchers.Main) { overlay?.updateResponse(events.last(), items, true) }
                            }
                        } else {
                            metricCommitGates.withMetric(metric) {
                                val snapshot = metricSessions.getValue(metric).sample(targetPackage, items = setOf(metric))
                                repository.appendSnapshot(sessionId, snapshot, metric)
                                withContext(Dispatchers.Main) {
                                    overlay?.updateMetric(metric, snapshot, items)
                                    count++
                                    updateNotification("${targetLabel(targetPackage)} · 已采集 $count 次")
                                }
                            }
                        }
                    }
                } else {
                    val sampler = collector.newSession().also { samplingSession = it }
                    sampleAtInterval(intervalMs) {
                        metricCommitGates.withSnapshot {
                            val snapshot = sampler.sample(targetPackage, items = items, minFrameStartNs = minFrameNs,
                                includeForegroundProcess = workflowMode == "normal")
                            currentCoroutineContext().ensureActive()
                            repository.appendSnapshot(sessionId, snapshot)
                            withContext(Dispatchers.Main) { overlay?.update(snapshot, items) }
                        }
                        if (trackingResponse) {
                            withContext(NonCancellable) {
                                val events = responseTimeTracker.drainCompleted(sessionId, android.os.SystemClock.uptimeMillis())
                                try { repository.appendResponseEvents(events) }
                                catch (e: Exception) { responseTimeTracker.restoreCompleted(sessionId, events); throw e }
                                if (events.isNotEmpty()) withContext(Dispatchers.Main) { overlay?.updateResponse(events.last(), items, false) }
                            }
                        }
                        count += 1
                        updateNotification("${targetLabel(targetPackage)} · 已采集 $count 次")
                    }
                }
                val exit = performanceSessionExit(stopRequested)
                terminalStatus = exit.first
                terminalError = exit.second
            } catch (e: CancellationException) {
                val exit = performanceSessionExit(stopRequested)
                terminalStatus = exit.first
                terminalError = exit.second
            } catch (e: Exception) {
                terminalStatus = PerformanceSessionStatus.FAILED
                terminalError = e.message ?: "Performance collection failed"
                Log.e(TAG, "Performance session failed", e)
            } finally {
                val closeFailure = closePerformanceResources(listOfNotNull(samplingSession) + metricSessions.values)
                if (closeFailure != null) {
                    val previousError = terminalError.takeIf { terminalStatus == PerformanceSessionStatus.FAILED }
                    terminalStatus = PerformanceSessionStatus.FAILED
                    terminalError = performanceFailureMessage(previousError, "Performance resource cleanup failed")
                    Log.e(TAG, "Failed to close performance resources", closeFailure)
                }
                withContext(NonCancellable) {
                    var saved = false
                    try {
                        try {
                            withContext(Dispatchers.Main) {
                                if (origin == null) {
                                    overlay?.hide()
                                    if (activeOverlay === overlay) activeOverlay = null
                                }
                            }
                        } catch (e: Exception) {
                            val previousError = terminalError.takeIf { terminalStatus == PerformanceSessionStatus.FAILED }
                            terminalStatus = PerformanceSessionStatus.FAILED
                            terminalError = performanceFailureMessage(previousError, "Performance overlay cleanup failed")
                            Log.e(TAG, "Failed to hide performance overlay", e)
                        }
                        if (!sessionCreated) {
                            repository.createSession(PerformanceSessionEntity(
                                id = sessionId, name = name, targetPackage = targetPackage,
                                status = terminalStatus, sampleIntervalMs = intervalMs,
                                selectedItems = selectedItems.getOrNull()?.joinToString(","),
                                workflowMode = workflowMode, endedAt = System.currentTimeMillis(), errorMsg = terminalError
                            ))
                        }
                        if (sessionCreated) {
                            try {
                                if (trackingResponse) repository.appendResponseEvents(responseTimeTracker.stop(sessionId))
                            } catch (e: Exception) {
                                val previousError = terminalError.takeIf { terminalStatus == PerformanceSessionStatus.FAILED }
                                terminalStatus = PerformanceSessionStatus.FAILED
                                terminalError = performanceFailureMessage(previousError, "Response timing persistence failed: ${e.message}")
                                Log.e(TAG, "Failed to persist response timing", e)
                            }
                            repository.finishSession(sessionId, terminalStatus, terminalError)
                        }
                        saved = true
                    } catch (e: Exception) {
                        Log.e(TAG, "Unable to persist performance session result", e)
                    } finally {
                        withContext(Dispatchers.Main) {
                            if (activeSessionId == sessionId) {
                                activeSessionId = null
                                samplingJob = null
                                if (origin == null) {
                                    operationGate.finishPerformance()
                                    if (!destroying) stopWhenIdle()
                                } else if (saved && terminalStatus == PerformanceSessionStatus.COMPLETED && !destroying) {
                                    observePreview(origin)
                                    Toast.makeText(this@PerformanceSessionService, R.string.perf_collection_stopped,
                                        Toast.LENGTH_SHORT).show()
                                } else {
                                    releasePreview(origin, R.string.perf_preview_failed)
                                }
                            }
                        }
                    }
                }
            }
        }
        jobAssigned.complete(Unit)
    }

    private suspend fun sampleAtInterval(intervalMs: Long, sample: suspend () -> Unit) {
        while (currentCoroutineContext().isActive) {
            val started = SystemClock.elapsedRealtime()
            sample()
            delay(performanceSamplingDelay(intervalMs, SystemClock.elapsedRealtime() - started))
        }
    }

    private fun handleStop(requestedId: String?) {
        val currentId = activeSessionId
        if (currentId != null) {
            if (requestedId.isNullOrBlank() || requestedId == currentId) {
                if (stopRequested) return
                stopRequested = true
                responseTimeTracker.closeToNewEvents(currentId)
                preview?.let { publishPreview(it, PerformancePreviewPhase.STOPPING_RECORDING) }
                samplingJob?.cancel()
            } else {
                updateNotification("性能采集中")
                Log.w(TAG, "Ignoring stop request for inactive session $requestedId")
            }
        } else {
            scope.launch {
                initialization.await()
                withContext(Dispatchers.Main) { stopWhenIdle() }
            }
        }
    }

    private fun requestReset(sessionId: String, metric: String) {
        scope.launch {
            val success = try {
                metricCommitGates.withMetric(metric) {
                    if (activeSessionId != sessionId || stopRequested) false else {
                        withContext(NonCancellable) {
                            val event = repository.recordReset(sessionId, metric)
                            if (event == null) false else {
                                withContext(Dispatchers.Main) {
                                    if (activeSessionId == sessionId) runCatching { activeOverlay?.reset(metric) }
                                        .onFailure { Log.w(TAG, "Failed to refresh reset display", it) }
                                }
                                true
                            }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Performance reset failed", error)
                false
            }
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(this@PerformanceSessionService,
                    if (success) R.string.perf_reset_done else R.string.perf_reset_failed,
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        destroying = true
        val run = preview
        if (run != null && activeSessionId == null) {
            CoroutineScope(Dispatchers.Main.immediate).launch {
                run.job?.cancelAndJoin()
                releasePreview(run)
            }
        }
        samplingJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopWhenIdle() {
        if (preview == null && activeSessionId == null && pendingRejections == 0) {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "性能会话", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(content: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setContentTitle("SoloPi-AI 性能采集")
        .setContentText(content)
        .setContentIntent(PendingIntent.getActivity(this, NOTIFICATION_ID, Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_NAV_TAB, "performance")
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()

    private fun startForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(content))
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
}
