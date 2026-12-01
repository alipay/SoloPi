package com.alipay.pi.testing

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import java.util.UUID

data class DirectRecordingState(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val startedAtMs: Long? = null,
    val recordingId: String? = null,
    val stoppedAtMs: Long? = null,
    val targetPackage: String? = null,
    val suggestedName: String? = null,
    val suggestedIntent: String? = null,
    val currentPackage: String? = null,
    val targetWindowObserved: Boolean = false,
    val rawTouchMode: Boolean = false,
    val floatingControlsEnabled: Boolean = false,
    val recordingError: Boolean = false,
    val rawSkippedCount: Int = 0,
    val unknownScrollCount: Int = 0,
    val inputTooLong: Boolean = false,
    val workflowSessionId: String? = null,
    val steps: List<TestStep> = emptyList(),
    val limitReached: Boolean = false
) {
    val hasDraft: Boolean get() = steps.isNotEmpty() || unknownScrollCount > 0 || inputTooLong
}

data class RecordingTarget(val packageName: String, val label: String, val icon: Drawable)

enum class RecordingStartResult {
    STARTED, BUSY, TARGET_UNAVAILABLE, LAUNCH_FAILED, LAUNCH_UNCONFIRMED,
    LOCAL_ADB_REQUIRED, RAW_UNAVAILABLE, MULTI_TOUCH_UNAVAILABLE, FLOATING_RAW_CONFLICT
}

internal enum class DirectInteractionType {
    WINDOW_CHANGE,
    CLICK,
    LONG_CLICK,
    INPUT_TEXT,
    FOCUS,
    SCROLL
}

internal data class DirectInteraction(
    val type: DirectInteractionType,
    val packageName: String,
    val timestampMs: Long,
    val resourceId: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val centerX: Int? = null,
    val centerY: Int? = null,
    val scrollDirection: String? = null,
    val sensitive: Boolean = false,
    val inputTooLong: Boolean = false,
    val exactText: Boolean = false,
    val recordedDisplay: RecordedDisplay? = null
)

private const val MAX_RECORDED_TEXT_LENGTH = 4_000

internal fun recordedInputTooLong(nodeText: String?, eventText: String?): Boolean =
    (nodeText?.length ?: 0) > MAX_RECORDED_TEXT_LENGTH || (eventText?.length ?: 0) > MAX_RECORDED_TEXT_LENGTH

internal fun scrollDirectionFromDeltas(x: Int, y: Int): String? = when {
    x == 0 && y == 0 -> null
    kotlin.math.abs(y.toLong()) >= kotlin.math.abs(x.toLong()) -> if (y > 0) "up" else "down"
    else -> if (x > 0) "left" else "right"
}

@Singleton
class DirectRecordingCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val operationGate: TestOperationGate,
    private val adb: AdbManager,
    private val settingsRepository: com.alipay.pi.data.repository.SoloPiSettingsRepository? = null
) {
    private val session = DirectRecordingSession(context.packageName)
    private val legacyScrollTracker = LegacyScrollDirectionTracker()
    private var legacyScrollSource: android.view.accessibility.AccessibilityNodeInfo? = null

    @Suppress("DEPRECATION")
    private fun resetLegacyScroll() {
        legacyScrollTracker.reset()
        legacyScrollSource?.recycle()
        legacyScrollSource = null
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rawScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var rawStream: RawTouchEventStream? = null
    private var rawMonitor: Job? = null
    private val stopMutex = Mutex()
    private val manualDispatchMutex = Mutex()
    private val manualActionGate = RecordingManualActionGate()
    private var recordingStartUptime = 0L
    @Volatile private var lastWindowChangeUptime = 0L

    val state: StateFlow<DirectRecordingState> = session.state

    init {
        rawScope.launch {
            state.map { if (it.isRecording) it.recordingId else null }.distinctUntilChanged().collect { id ->
                DirectRecordingNotification.update(context, id)
            }
        }
    }

    fun availableTargets(): List<RecordingTarget> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0).mapNotNull { info ->
            val packageName = info.activityInfo?.packageName ?: return@mapNotNull null
            if (packageName == context.packageName) return@mapNotNull null
            runCatching {
                RecordingTarget(packageName, info.loadLabel(pm).toString(), info.loadIcon(pm))
            }.getOrNull()
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
    }

    fun lastTargetPackage(): String? =
        context.getSharedPreferences("direct_recording", Context.MODE_PRIVATE)
            .getString("last_target_package", null)

    suspend fun startTarget(targetPackage: String, suggestedName: String?, suggestedIntent: String?, rawTouchMode: Boolean = false, workflowSessionId: String? = null,
                            rawMultiTouchMode: Boolean = false): RecordingStartResult {
        if (rawMultiTouchMode && !rawTouchMode) return RecordingStartResult.RAW_UNAVAILABLE
        val launchIntent = context.packageManager.getLaunchIntentForPackage(targetPackage)
            ?: return RecordingStartResult.TARGET_UNAVAILABLE
        if (targetPackage == context.packageName) return RecordingStartResult.TARGET_UNAVAILABLE
        val floatingControls = settingsRepository?.settingsFlow?.first()?.automationFloatingControls ?: false
        if (floatingControls && rawTouchMode) return RecordingStartResult.FLOATING_RAW_CONFLICT
        if (rawTouchMode && !adb.isLocalConnected) return RecordingStartResult.LOCAL_ADB_REQUIRED
        val device = if (rawTouchMode) (RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found)?.device
            ?: return RecordingStartResult.RAW_UNAVAILABLE else null
        if (rawMultiTouchMode && device?.protocol != RawTouchDeviceDiscovery.Protocol.TYPE_B) return RecordingStartResult.MULTI_TOUCH_UNAVAILABLE
        val startedAt = startWithId(targetPackage, suggestedName, suggestedIntent, rawTouchMode, workflowSessionId, floatingControls)
            ?: return RecordingStartResult.BUSY
        return try {
            if (!launchIfActive(startedAt, launchIntent)) return RecordingStartResult.LAUNCH_UNCONFIRMED
            val observed = withTimeoutOrNull(4_000L) {
                while (true) {
                    val current = state.value
                    if (current.recordingId != startedAt || current.targetWindowObserved || !current.isRecording) break
                    if (withContext(Dispatchers.Main.immediate) { isConfirmedActiveTarget(targetPackage) }) {
                        acceptInitialWindow(startedAt, targetPackage)
                    }
                    delay(100L)
                }
                state.value
            }
            if (observed?.recordingId != startedAt || !observed.targetWindowObserved || !observed.isRecording) {
                discardIfActive(startedAt)
                return RecordingStartResult.LAUNCH_UNCONFIRMED
            }
            if (device != null) {
                val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                    ?: run { discardIfActive(startedAt); return RecordingStartResult.RAW_UNAVAILABLE }
                @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
                val rotation = display.rotation
                val naturalWidth = if (rotation % 2 == 0) metrics.widthPixels else metrics.heightPixels
                val naturalHeight = if (rotation % 2 == 0) metrics.heightPixels else metrics.widthPixels
                val mapping = RawTouchCoordinateProbe.discover(adb, device, metrics.widthPixels, metrics.heightPixels, rotation)
                    ?: run { discardIfActive(startedAt); return RecordingStartResult.RAW_UNAVAILABLE }
                val openedStream = try {
                    RawTouchEventStream.open(adb, device, naturalWidth, naturalHeight, rotation, mapping,
                        onGesture = { gesture -> mainHandler.postDelayed({ acceptRawGesture(gesture, targetPackage, startedAt, rotation, metrics.widthPixels, metrics.heightPixels) }, 250L) },
                        onSkipped = { mainHandler.post { session.skipRaw(startedAt) } },
                        onFailure = { mainHandler.post { failRawRecording(startedAt) } },
                        onMultiGesture = if (rawMultiTouchMode) ({ gesture -> mainHandler.postDelayed({
                            acceptRawMultiGesture(gesture, targetPackage, startedAt, rotation, metrics.widthPixels, metrics.heightPixels)
                        }, 250L) }) else null)
                } catch (error: CancellationException) { throw error } catch (_: Exception) {
                    discardIfActive(startedAt)
                    return RecordingStartResult.RAW_UNAVAILABLE
                }
                if (!adoptStream(startedAt, openedStream)) {
                    openedStream.close()
                    return RecordingStartResult.LAUNCH_UNCONFIRMED
                }
                if (openedStream.state != RawTouchEventStream.State.RUNNING) {
                    discardIfActive(startedAt)
                    return RecordingStartResult.RAW_UNAVAILABLE
                }
                val monitor = rawScope.launch {
                    while (isActive) {
                        delay(2_000L)
                        val found = RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found
                        val currentMapping = if (found?.device == device) RawTouchCoordinateProbe.discover(adb, device, metrics.widthPixels, metrics.heightPixels, rotation) else null
                        if (found?.device != device || currentMapping != mapping) {
                            mainHandler.post { failRawRecording(startedAt) }
                            break
                        }
                    }
                }
                if (!adoptMonitor(startedAt, monitor)) {
                    monitor.cancel()
                    return RecordingStartResult.LAUNCH_UNCONFIRMED
                }
            }
            if (!isActiveRecording(startedAt)) return RecordingStartResult.LAUNCH_UNCONFIRMED
            context.getSharedPreferences("direct_recording", Context.MODE_PRIVATE).edit()
                .putString("last_target_package", targetPackage).apply()
            RecordingStartResult.STARTED
        } catch (error: CancellationException) {
            discardIfActive(startedAt)
            throw error
        } catch (_: Exception) {
            discardIfActive(startedAt)
            RecordingStartResult.LAUNCH_FAILED
        }
    }

    @Synchronized private fun discardIfActive(startedAt: String?) {
        if (state.value.isRecording && state.value.recordingId == startedAt) discard()
    }

    @Synchronized private fun startWithId(targetPackage: String, suggestedName: String?, suggestedIntent: String?,
                                          rawTouchMode: Boolean, workflowSessionId: String?, floatingControls: Boolean): String? =
        if (start(targetPackage, suggestedName, suggestedIntent, rawTouchMode, workflowSessionId, floatingControls)) state.value.recordingId else null

    @Synchronized private fun isActiveRecording(id: String): Boolean = state.value.isRecording && state.value.recordingId == id
    @Synchronized private fun launchIfActive(id: String, intent: Intent): Boolean {
        if (!isActiveRecording(id)) return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
    @Synchronized private fun acceptInitialWindow(id: String, targetPackage: String) {
        if (isActiveRecording(id)) session.accept(DirectInteraction(DirectInteractionType.WINDOW_CHANGE, targetPackage, SystemClock.uptimeMillis()))
    }
    private fun isConfirmedActiveTarget(targetPackage: String): Boolean {
        val service = AccessibilityCoreService.instance ?: return false
        val epoch = service.windowEpoch.get()
        val root = service.rootInActiveWindow ?: return false
        return try {
            if (!root.refresh() || root.packageName?.toString() != targetPackage) return false
            val windows = service.windows ?: return false
            try {
                val active = windows.filter { it.isActive && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                active.size == 1 && active.single().id == root.windowId && epoch == service.windowEpoch.get()
            } finally { windows.forEach { @Suppress("DEPRECATION") it.recycle() } }
        } catch (_: Exception) { false }
        finally { @Suppress("DEPRECATION") root.recycle() }
    }
    @Synchronized private fun adoptStream(id: String, stream: RawTouchEventStream): Boolean {
        if (!isActiveRecording(id)) return false
        rawStream = stream
        return true
    }
    @Synchronized private fun adoptMonitor(id: String, monitor: Job): Boolean {
        if (!isActiveRecording(id)) return false
        rawMonitor = monitor
        return true
    }

    @Synchronized fun start(
        targetPackage: String? = null,
        suggestedName: String? = null,
        suggestedIntent: String? = null,
        rawTouchMode: Boolean = false,
        workflowSessionId: String? = null,
        floatingControlsEnabled: Boolean = false
    ): Boolean {
        if (state.value.isRecording || state.value.hasDraft) return false
        if (!operationGate.tryStartRecording()) return false
        return try {
            recordingStartUptime = SystemClock.uptimeMillis()
            resetLegacyScroll()
            lastWindowChangeUptime = recordingStartUptime
            session.start(targetPackage, suggestedName, suggestedIntent, rawTouchMode, workflowSessionId, floatingControlsEnabled)
            manualActionGate.reset(state.value.recordingId)
            true
        } catch (error: Exception) {
            operationGate.finishRecording()
            throw error
        }
    }

    @Synchronized fun stop() {
        resetLegacyScroll()
        session.stop()
        manualActionGate.reset(null)
        rawMonitor?.cancel(); rawMonitor = null
        rawStream?.close(); rawStream = null
        operationGate.finishRecording()
    }

    /** Stop reading first, then let already completed gestures finish their safety checks. */
    suspend fun stopAndAwait(expectedRecordingId: String? = null) = withContext(NonCancellable) {
      manualDispatchMutex.withLock {
        stopMutex.withLock {
            val id = synchronized(this@DirectRecordingCoordinator) {
                if (!state.value.isRecording || expectedRecordingId != null && state.value.recordingId != expectedRecordingId) return@withLock
                val stream = rawStream
                if (!state.value.rawTouchMode || stream == null) { stop(); return@withLock }
                rawMonitor?.cancel(); rawMonitor = null
                stream.close(); rawStream = null
                state.value.recordingId
            }
            val barrier = CompletableDeferred<Unit>()
            // Code security: the barrier runs after already queued window checks on the same handler.
            if (mainHandler.postDelayed({ barrier.complete(Unit) }, 250L)) barrier.await()
            synchronized(this@DirectRecordingCoordinator) {
                if (state.value.isRecording && state.value.recordingId == id) stop()
            }
        }
      }
    }

    @Synchronized fun discard() {
        resetLegacyScroll()
        session.discard()
        manualActionGate.reset(null)
        rawMonitor?.cancel(); rawMonitor = null
        rawStream?.close(); rawStream = null
        operationGate.finishRecording()
    }

    /** Discard only the requested session after any in-flight manual dispatch has settled. */
    suspend fun discardAndAwait(expected: DirectRecordingState): Boolean {
        if (expected.isRecording) stopAndAwait(expected.recordingId)
        return synchronized(this) {
            val current = state.value
            if (current.recordingId != expected.recordingId || current.isRecording ||
                (!expected.isRecording && current != expected)) return@synchronized false
            discard()
            true
        }
    }

    @Synchronized fun discardIfUnchanged(expected: DirectRecordingState): Boolean {
        if (!session.discardIfUnchanged(expected)) return false
        resetLegacyScroll()
        rawMonitor?.cancel(); rawMonitor = null
        rawStream?.close(); rawStream = null
        operationGate.finishRecording()
        return true
    }

    /** Stops only the workflow that owns this draft; an unrelated recording is never replaced. */
    suspend fun stopWorkflow(sessionId: String): DirectRecordingState? {
        val current = synchronized(this) { state.value }
        if (current.workflowSessionId != sessionId || (!current.isRecording && !current.hasDraft)) return null
        if (current.isRecording) stopAndAwait(current.recordingId)
        return synchronized(this) { state.value.takeIf {
            it.workflowSessionId == sessionId && it.recordingId == current.recordingId && !it.isRecording
        } }
    }

    @Synchronized fun discardWorkflow(sessionId: String) {
        if (state.value.workflowSessionId == sessionId && !state.value.isRecording) discard()
    }

    fun hasActiveExecution(): Boolean = operationGate.hasActiveExecution()

    fun removeStep(stepId: String) = session.removeStep(stepId)

    fun moveStep(stepId: String, delta: Int) = session.moveStep(stepId, delta)

    fun addDraftScroll(direction: String) = session.addDraftScroll(direction)

    @Synchronized internal fun beginManualAction(recordingId: String): Boolean {
        if (!isActiveRecording(recordingId) || state.value.isPaused) return false
        resetLegacyScroll()
        return manualActionGate.begin(recordingId, SystemClock.uptimeMillis())
    }

    @Synchronized internal fun pauseRecording(recordingId: String, alreadyIsolated: Boolean = false): Boolean {
        if (!isActiveRecording(recordingId) || state.value.isPaused) return false
        resetLegacyScroll()
        if (alreadyIsolated) {
            if (!manualActionGate.isActive(recordingId)) return false
        } else if (!manualActionGate.begin(recordingId, SystemClock.uptimeMillis())) return false
        return session.setPaused(recordingId, true)
    }

    @Synchronized internal fun resumeRecording(recordingId: String): Boolean {
        if (!isActiveRecording(recordingId) || !state.value.isPaused) return false
        if (!manualActionGate.end(recordingId, SystemClock.uptimeMillis())) {
            session.stopWithError()
            stop()
            return false
        }
        resetLegacyScroll()
        return session.setPaused(recordingId, false)
    }

    @Synchronized internal fun finishManualAction(recordingId: String, step: TestStep?): Boolean {
        if (!isActiveRecording(recordingId)) return false
        if (!manualActionGate.end(recordingId, SystemClock.uptimeMillis())) {
            session.stopWithError()
            stop()
            return false
        }
        if (step == null) return true
        if (!session.appendManual(step, recordingId)) return false
        if (step.toolName in setOf("phone_press_home", "phone_press_back", "phone_press_recents")) session.markForegroundDeparture(recordingId)
        return true
    }

    /** A dispatched action and its recording are one operation with respect to normal stop requests. */
    internal suspend fun dispatchManualAction(recordingId: String, step: TestStep,
        settle: suspend () -> Boolean,
        dispatch: suspend () -> ManualDispatchResult): ManualDispatchResult = withContext(NonCancellable) {
        manualDispatchMutex.withLock {
            val canDispatch = synchronized(this@DirectRecordingCoordinator) {
                isActiveRecording(recordingId) && manualActionGate.isActive(recordingId) && state.value.steps.size < 500
            }
            if (!canDispatch) {
                synchronized(this@DirectRecordingCoordinator) {
                    if (isActiveRecording(recordingId) && manualActionGate.isActive(recordingId)) finishManualAction(recordingId, null)
                }
                return@withLock ManualDispatchResult.REJECTED
            }
            val outcome = try { dispatch() } catch (_: Exception) { ManualDispatchResult.UNCERTAIN }
            // The UI blocks further touches while delayed accessibility events are drained.
            val settled = outcome != ManualDispatchResult.SUCCESS || try { settle() } catch (_: Exception) { false }
            synchronized(this@DirectRecordingCoordinator) {
                when (outcome) {
                    ManualDispatchResult.SUCCESS -> if (!finishManualAction(recordingId, step)) {
                        if (isActiveRecording(recordingId)) { session.stopWithError(); stop() }
                        ManualDispatchResult.UNCERTAIN
                    } else if (!settled) {
                        // Retain the confirmed action and pause until the user checks the draft.
                        if (isActiveRecording(recordingId) && !pauseRecording(recordingId)) { session.stopWithError(); stop() }
                        ManualDispatchResult.UNCERTAIN
                    } else ManualDispatchResult.SUCCESS
                    ManualDispatchResult.REJECTED -> { finishManualAction(recordingId, null); outcome }
                    ManualDispatchResult.UNCERTAIN -> {
                        if (isActiveRecording(recordingId) && !pauseRecording(recordingId, alreadyIsolated = true)) { session.stopWithError(); stop() }
                        outcome
                    }
                }
            }
        }
    }

    @Synchronized fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!state.value.isRecording) return
        if (event.eventTime <= recordingStartUptime) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            resetLegacyScroll()
            lastWindowChangeUptime = maxOf(lastWindowChangeUptime, event.eventTime.takeIf { it > 0 } ?: SystemClock.uptimeMillis())
        }
        if (manualActionGate.overlaps(state.value.recordingId, event.eventTime, event.eventTime)) return
        if (event.eventType in setOf(AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_VIEW_FOCUSED)) resetLegacyScroll()
        val eventPackage = event.packageName?.toString()
        val inputMethods = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (eventPackage != null && inputMethods?.enabledInputMethodList?.any { it.packageName == eventPackage } == true) return
        val interaction = event.toDirectInteraction() ?: return
        session.accept(interaction)
        if (!state.value.isRecording) operationGate.finishRecording()
    }

    @Synchronized fun onAccessibilityDisconnected() {
        if (state.value.isRecording) {
            session.stopWithError()
            stop()
        }
    }

    @Synchronized private fun failRawRecording(startedAt: String?) {
        if (state.value.isRecording && state.value.rawTouchMode && state.value.recordingId == startedAt) {
            session.stopWithError()
            rawMonitor?.cancel(); rawMonitor = null
            rawStream?.close(); rawStream = null
            operationGate.finishRecording()
        }
    }

    @Synchronized private fun acceptRawGesture(gesture: RawTouchParser.Gesture, target: String, startedAt: String?, rotation: Int, width: Int, height: Int) {
        val current = state.value
        if (!current.isRecording || current.isPaused || !current.rawTouchMode || current.recordingId != startedAt) return
        val end = gesture.startedAtUptimeMs + gesture.durationMs.coerceAtLeast(0)
        if (end < gesture.startedAtUptimeMs || manualActionGate.overlaps(startedAt, gesture.startedAtUptimeMs, end)) return
        val service = AccessibilityCoreService.instance
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        if (lastWindowChangeUptime >= gesture.startedAtUptimeMs || service == null || display == null ||
            display.rotation != rotation || !RawTouchWindowSafety.permits(service, target, gesture.windowCheckPoints)) {
            session.skipRaw(startedAt)
            return
        }
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
        if (metrics.widthPixels != width || metrics.heightPixels != height) { session.skipRaw(startedAt); return }
        val step = RawTouchStepFactory.create(gesture, metrics.widthPixels, metrics.heightPixels, rotation,
            ViewConfiguration.get(context).scaledTouchSlop, ViewConfiguration.getLongPressTimeout().toLong())
        if (step == null) { session.skipRaw(startedAt); return }
        session.appendRaw(step, startedAt)
        if (!state.value.isRecording) { rawMonitor?.cancel(); rawMonitor = null; rawStream?.close(); rawStream = null; operationGate.finishRecording() }
    }

    @Synchronized private fun acceptRawMultiGesture(gesture: RawMultiTouchCapture.Result.Complete, target: String, startedAt: String?, rotation: Int, width: Int, height: Int) {
        val current = state.value
        if (!current.isRecording || current.isPaused || !current.rawTouchMode || current.recordingId != startedAt) return
        val duration = gesture.samples.lastOrNull()?.offsetMs ?: return
        val end = gesture.startedAtUptimeMs + duration.coerceAtLeast(0)
        if (end < gesture.startedAtUptimeMs || manualActionGate.overlaps(startedAt, gesture.startedAtUptimeMs, end)) return
        val service = AccessibilityCoreService.instance
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        // Code security: authorize the whole captured gesture against the current session and target window.
        if (lastWindowChangeUptime >= gesture.startedAtUptimeMs || service == null || display == null ||
            display.rotation != rotation || !RawTouchWindowSafety.permits(service, target, gesture.windowCheckPoints)) {
            session.skipRaw(startedAt); return
        }
        @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
        if (metrics.widthPixels != width || metrics.heightPixels != height) { session.skipRaw(startedAt); return }
        val step = RawMultiTouchStepFactory.create(gesture, width, height, rotation)
        if (step == null) { session.skipRaw(startedAt); return }
        session.appendRaw(step, startedAt)
        if (!state.value.isRecording) { rawMonitor?.cancel(); rawMonitor = null; rawStream?.close(); rawStream = null; operationGate.finishRecording() }
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityEvent.toDirectInteraction(): DirectInteraction? {
        val packageName = packageName?.toString()?.trim().orEmpty()
        if (packageName.isEmpty()) return null
        val type = when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> DirectInteractionType.WINDOW_CHANGE
            AccessibilityEvent.TYPE_VIEW_CLICKED -> DirectInteractionType.CLICK
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> DirectInteractionType.LONG_CLICK
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> DirectInteractionType.INPUT_TEXT
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> DirectInteractionType.FOCUS
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> DirectInteractionType.SCROLL
            else -> return null
        }
        if (type == DirectInteractionType.WINDOW_CHANGE) {
            return DirectInteraction(type, packageName, eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis())
        }
        val node = source
        return try {
            if (type == DirectInteractionType.FOCUS && node?.isEditable != true) return null
            val bounds = Rect()
            node?.getBoundsInScreen(bounds)
            val recordedDisplay = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val window = node?.window
                    if (window != null) {
                        val primary = try { window.displayId == Display.DEFAULT_DISPLAY } finally { window.recycle() }
                        if (!primary) return@runCatching null
                    }
                }
                val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching null
                val rotation = display.rotation
                @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
                if (display.rotation != rotation || rotation !in 0..3 || metrics.widthPixels !in 2..16384 || metrics.heightPixels !in 2..16384 ||
                    bounds.isEmpty || bounds.centerX() !in 0 until metrics.widthPixels || bounds.centerY() !in 0 until metrics.heightPixels) null
                else RecordedDisplay(metrics.widthPixels, metrics.heightPixels, rotation)
            }.getOrNull()
            val centerX = bounds.centerX().takeIf { recordedDisplay != null }
            val centerY = bounds.centerY().takeIf { recordedDisplay != null }
            val nodeText = node?.text?.toString()
            val eventText = text.takeIf { it.isNotEmpty() }?.joinToString("")
            val tooLong = type == DirectInteractionType.INPUT_TEXT && recordedInputTooLong(nodeText, eventText)
            val capturedText = if (type == DirectInteractionType.INPUT_TEXT) {
                nodeText ?: eventText ?: "".takeIf { removedCount > 0 && addedCount == 0 && fromIndex == 0 && beforeText?.length == removedCount }
            } else {
                recordedInteractionLabel(nodeText, text.map { it.toString() })
            }
            val direction = if (type == DirectInteractionType.SCROLL) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) scrollDirectionFromDeltas(scrollDeltaX, scrollDeltaY)
                else {
                    if (node == null || legacyScrollSource != node) resetLegacyScroll()
                    if (node != null && legacyScrollSource == null) legacyScrollSource = android.view.accessibility.AccessibilityNodeInfo.obtain(node)
                    val identity = node?.let {
                        val id = it.viewIdResourceName ?: "<node>"
                        val cls = it.className?.toString()
                        if (id.isBlank() || cls.isNullOrBlank()) null else LegacyScrollDirectionTracker.Identity(
                            packageName, it.windowId, id, cls, bounds.left, bounds.top, bounds.right, bounds.bottom)
                    }
                    legacyScrollTracker.observe(identity, eventTime, scrollX, scrollY, maxScrollX, maxScrollY,
                        fromIndex, toIndex, itemCount)
                }
            } else null
            DirectInteraction(
                type = type,
                packageName = packageName,
                timestampMs = eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis(),
                resourceId = node?.viewIdResourceName?.trim().takeUnless(String?::isNullOrEmpty),
                text = capturedText?.takeIf { !tooLong }
                    ?.take(MAX_RECORDED_TEXT_LENGTH),
                contentDescription = node?.contentDescription?.toString()?.trim()
                    .takeUnless(String?::isNullOrEmpty)
                    ?.take(MAX_RECORDED_LABEL_LENGTH),
                centerX = centerX,
                centerY = centerY,
                scrollDirection = direction,
                sensitive = isPassword || node?.isPassword == true,
                inputTooLong = tooLong,
                exactText = type == DirectInteractionType.CLICK && nodeText != null &&
                    nodeText == capturedText && nodeText.length <= MAX_RECORDED_LABEL_LENGTH,
                recordedDisplay = recordedDisplay
            )
        } finally {
            node?.recycle()
        }
    }

    private companion object {
        const val MAX_RECORDED_LABEL_LENGTH = 300
    }
}

/** Event text can contain labels from separate child nodes; concatenating them cannot locate either node. */
internal fun recordedInteractionLabel(nodeText: String?, eventText: List<String>): String? =
    nodeText?.trim()?.takeIf(String::isNotEmpty)
        ?: eventText.firstNotNullOfOrNull { it.trim().takeIf(String::isNotEmpty) }

internal class DirectRecordingSession(
    private val controllerPackage: String
) {
    private val mutableState = kotlinx.coroutines.flow.MutableStateFlow(DirectRecordingState())
    val state: StateFlow<DirectRecordingState> = mutableState

    private var lastSignature: String? = null
    private var lastAcceptedAtMs: Long = Long.MIN_VALUE
    private var lastInputField: InputField? = null

    private data class InputField(val packageName: String, val resourceId: String, val x: Int, val y: Int)

    private fun DirectInteraction.inputField(): InputField? {
        val id = resourceId?.takeIf(String::isNotBlank) ?: return null
        return InputField(packageName, id, centerX ?: return null, centerY ?: return null)
    }

    @Synchronized
    fun start(
        targetPackage: String? = null,
        suggestedName: String? = null,
        suggestedIntent: String? = null,
        rawTouchMode: Boolean = false,
        workflowSessionId: String? = null,
        floatingControlsEnabled: Boolean = false
    ) {
        resetDeduplication()
        mutableState.value = DirectRecordingState(
            isRecording = true,
            startedAtMs = System.currentTimeMillis(),
            recordingId = UUID.randomUUID().toString(),
            targetPackage = targetPackage,
            rawTouchMode = rawTouchMode,
            floatingControlsEnabled = floatingControlsEnabled,
            workflowSessionId = workflowSessionId,
            suggestedName = suggestedName?.trim()?.takeIf(String::isNotEmpty),
            suggestedIntent = suggestedIntent?.trim()?.takeIf(String::isNotEmpty)
        )
    }

    @Synchronized
    fun stop() {
        mutableState.value = mutableState.value.copy(
            isRecording = false,
            isPaused = false,
            stoppedAtMs = System.currentTimeMillis()
        )
        resetDeduplication()
    }

    @Synchronized fun setPaused(recordingId: String, paused: Boolean): Boolean {
        val current = mutableState.value
        if (!current.isRecording || current.recordingId != recordingId || current.isPaused == paused) return false
        resetDeduplication()
        mutableState.value = current.copy(isPaused = paused)
        return true
    }

    @Synchronized
    fun stopWithError() {
        stop()
        mutableState.value = mutableState.value.copy(recordingError = true)
    }

    @Synchronized
    fun appendRaw(step: TestStep, startedAt: String?) {
        val current = mutableState.value
        if (!current.isRecording || current.isPaused || !current.rawTouchMode || current.recordingId != startedAt) return
        mutableState.value = current.copy(steps = current.steps + step).bounded()
    }

    @Synchronized fun appendManual(step: TestStep, recordingId: String): Boolean {
        val current = mutableState.value
        if (!current.isRecording || current.isPaused || current.recordingId != recordingId || current.steps.size >= MAX_STEPS) return false
        resetDeduplication()
        mutableState.value = current.copy(steps = current.steps + step)
        return true
    }

    @Synchronized fun markForegroundDeparture(recordingId: String) {
        val current = mutableState.value
        if (current.isRecording && current.recordingId == recordingId) {
            mutableState.value = current.copy(currentPackage = null)
            resetDeduplication()
        }
    }

    @Synchronized
    fun skipRaw(startedAt: String?) {
        val current = mutableState.value
        if (!current.isRecording || !current.rawTouchMode || current.recordingId != startedAt) return
        mutableState.value = current.copy(rawSkippedCount = (current.rawSkippedCount + 1).coerceAtMost(1_000_000))
    }

    @Synchronized
    fun discard() {
        resetDeduplication()
        mutableState.value = DirectRecordingState()
    }

    @Synchronized
    fun discardIfUnchanged(expected: DirectRecordingState): Boolean {
        if (expected.isRecording || mutableState.value != expected) return false
        discard()
        return true
    }

    @Synchronized
    fun removeStep(stepId: String) {
        mutableState.value = mutableState.value.copy(
            steps = mutableState.value.steps.filterNot { it.id == stepId }
        )
        resetDeduplication()
    }

    @Synchronized
    fun addDraftScroll(direction: String) {
        val current = mutableState.value
        if (current.isRecording || current.startedAtMs == null || direction !in setOf("up", "down", "left", "right") ||
            current.steps.size >= MAX_STEPS) return
        mutableState.value = current.copy(steps = current.steps + TestStep(
            toolName = "phone_scroll", arguments = mapOf("direction" to direction), expected = "Scroll $direction"
        ))
        resetDeduplication()
    }

    @Synchronized
    fun moveStep(stepId: String, delta: Int) {
        if (delta == 0) return
        val steps = mutableState.value.steps.toMutableList()
        val from = steps.indexOfFirst { it.id == stepId }
        if (from < 0) return
        val to = (from + delta).coerceIn(0, steps.lastIndex)
        if (from == to) return
        val step = steps.removeAt(from)
        steps.add(to, step)
        mutableState.value = mutableState.value.copy(steps = steps)
        resetDeduplication()
    }

    @Synchronized
    fun accept(interaction: DirectInteraction) {
        var current = mutableState.value
        if (!current.isRecording || current.isPaused || interaction.packageName == controllerPackage) return
        if (current.rawTouchMode && (interaction.type != DirectInteractionType.WINDOW_CHANGE || interaction.packageName != current.targetPackage)) return
        if (interaction.packageName in IGNORED_EVENT_PACKAGES) return
        if (interaction.type == DirectInteractionType.SCROLL && interaction.scrollDirection == null) {
            resetDeduplication()
            mutableState.value = current.copy(unknownScrollCount = (current.unknownScrollCount + 1).coerceAtMost(1_000_000))
            return
        }
        if (interaction.sensitive && interaction.type == DirectInteractionType.INPUT_TEXT) {
            resetDeduplication()
            return
        }
        if (interaction.type == DirectInteractionType.INPUT_TEXT && interaction.inputTooLong) {
            val field = interaction.inputField()
            val steps = if (field != null && field == lastInputField && current.steps.lastOrNull()?.toolName == "phone_input_text")
                current.steps.dropLast(1) else current.steps
            resetDeduplication()
            mutableState.value = current.copy(isRecording = false, stoppedAtMs = System.currentTimeMillis(),
                inputTooLong = true, steps = steps)
            return
        }

        var steps = current.steps
        var targetPackage = current.targetPackage
        var currentPackage = current.currentPackage
        val isTransientPackage = interaction.packageName in TRANSIENT_SYSTEM_PACKAGES

        if (!isTransientPackage && interaction.packageName != currentPackage) {
            if (targetPackage == null) targetPackage = interaction.packageName
            val openStep = TestStep(
                toolName = "phone_open_app",
                arguments = mapOf("package_name" to interaction.packageName, "recorded_foreground_transition" to true),
                expected = "Open ${interaction.packageName}"
            )
            if (steps.lastOrNull()?.let {
                    it.toolName == openStep.toolName && it.arguments == openStep.arguments
                } != true
            ) {
                steps = steps + openStep
            }
            currentPackage = interaction.packageName
        }

        if (interaction.type == DirectInteractionType.WINDOW_CHANGE) {
            resetDeduplication()
            mutableState.value = current.copy(
                targetPackage = targetPackage,
                currentPackage = currentPackage,
                targetWindowObserved = current.targetWindowObserved || interaction.packageName == targetPackage,
                steps = steps
            ).bounded()
            return
        }

        val step = interaction.toStep() ?: return
        val signature = "${interaction.packageName}|${step.toolName}|${step.arguments}"
        val inputField = if (interaction.type == DirectInteractionType.INPUT_TEXT) interaction.inputField() else null
        val elapsed = interaction.timestampMs - lastAcceptedAtMs

        if (step.toolName == "phone_input_text" && steps.lastOrNull()?.toolName == step.toolName &&
            inputField != null && inputField == lastInputField && elapsed in 0..INPUT_COALESCE_WINDOW_MS
        ) {
            steps = steps.dropLast(1) + step
        } else {
            val debounceMs = when (interaction.type) {
                DirectInteractionType.CLICK -> 0L
                DirectInteractionType.SCROLL -> SCROLL_DEBOUNCE_MS
                else -> EVENT_DEBOUNCE_MS
            }
            if (step.toolName != "phone_input_text" && signature == lastSignature && elapsed in 0..debounceMs) return
            steps = steps + step
        }

        lastSignature = signature
        lastAcceptedAtMs = interaction.timestampMs
        lastInputField = inputField
        mutableState.value = current.copy(
            targetPackage = targetPackage,
            currentPackage = currentPackage,
            steps = steps
        ).bounded()
    }

    private fun DirectInteraction.toStep(): TestStep? = when (type) {
        DirectInteractionType.FOCUS -> if (centerX != null && centerY != null) {
            TestStep(toolName = "phone_click", arguments = mapOf("x" to centerX, "y" to centerY), expected = "Focus input", recordedDisplay = recordedDisplay)
        } else resourceId?.takeIf(String::isNotBlank)?.let {
            TestStep(toolName = "phone_focus_element", arguments = mapOf("resource_id" to it), expected = "Focus input")
        }
        DirectInteractionType.CLICK -> {
            val locator = buildMap<String, Any?> {
                resourceId?.takeIf(String::isNotBlank)?.let { put("resource_id", it) }
                if (!sensitive) {
                    text?.takeIf(String::isNotBlank)?.let { put("text", it.take(300)) }
                    if (exactText && !text.isNullOrBlank()) put("exact_text", true)
                    contentDescription?.takeIf(String::isNotBlank)?.let { put("desc", it) }
                    if (!text.isNullOrBlank() && (!resourceId.isNullOrBlank() || !contentDescription.isNullOrBlank())) {
                        put("recorded_stable_fallback", true)
                    }
                }
            }
            if (locator.isNotEmpty()) {
                TestStep(
                    toolName = "phone_click_element",
                    arguments = locator,
                    expected = "Click ${if (sensitive) resourceId else text ?: contentDescription ?: resourceId}"
                )
            } else if (centerX != null && centerY != null) {
                TestStep(
                    toolName = "phone_click",
                    arguments = mapOf("x" to centerX, "y" to centerY),
                    expected = "Click ($centerX, $centerY)", recordedDisplay = recordedDisplay
                )
            } else null
        }
        DirectInteractionType.LONG_CLICK -> if (centerX != null && centerY != null) {
            TestStep(
                toolName = "phone_long_click",
                arguments = mapOf("x" to centerX, "y" to centerY, "duration_ms" to 500L),
                expected = "Long-click ($centerX, $centerY)", recordedDisplay = recordedDisplay
            )
        } else null
        DirectInteractionType.INPUT_TEXT -> text?.let {
            TestStep(
                toolName = "phone_input_text",
                arguments = mapOf("text" to it, "clearFirst" to true),
                expected = "Input text"
            )
        }
        DirectInteractionType.SCROLL -> scrollDirection?.let { direction -> TestStep(
            toolName = "phone_scroll",
            arguments = buildMap {
                put("direction", direction)
                resourceId?.takeIf(String::isNotBlank)?.let { put("resource_id", it) }
                contentDescription?.takeIf(String::isNotBlank)?.let { put("desc", it) }
                if (size > 1) { put("node_scope", true); put("recorded_node_scroll", true) }
            },
            expected = "Scroll $direction"
        ) }
        DirectInteractionType.WINDOW_CHANGE -> null
    }

    private fun DirectRecordingState.bounded(): DirectRecordingState {
        if (steps.size <= MAX_STEPS) return this
        return copy(
            isRecording = false,
            stoppedAtMs = System.currentTimeMillis(),
            steps = steps.take(MAX_STEPS),
            limitReached = true
        )
    }

    private fun resetDeduplication() {
        lastSignature = null
        lastAcceptedAtMs = Long.MIN_VALUE
        lastInputField = null
    }

    private companion object {
        const val MAX_STEPS = 500
        const val EVENT_DEBOUNCE_MS = 400L
        const val SCROLL_DEBOUNCE_MS = 1_500L
        const val INPUT_COALESCE_WINDOW_MS = 2_000L

        val IGNORED_EVENT_PACKAGES = setOf(
            "com.android.systemui",
            "com.miui.home",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher3"
        )
        val TRANSIENT_SYSTEM_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.miui.securitycenter",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )
    }
}
