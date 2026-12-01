package com.alipay.pi.service.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.Notification
import android.content.Intent
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.inputmethod.EditorInfo
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.adb.WirelessAdbPairing
import com.alipay.pi.testing.DirectRecordingCoordinator
import com.alipay.pi.testing.LiveControlCoordinator
import com.alipay.pi.testing.ImageTemplateAction
import com.alipay.pi.testing.ResponseTimeTracker
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Core accessibility service for phone automation.
 * Provides gesture dispatch, node tree access, and screenshot capabilities.
 *
 * Must be enabled by the user in System Settings > Accessibility.
 */
@AndroidEntryPoint
class AccessibilityCoreService : AccessibilityService() {

    internal val inputSessionEpoch = java.util.concurrent.atomic.AtomicLong()
    internal val windowEpoch = java.util.concurrent.atomic.AtomicLong()
    @Volatile internal var lastWindowChangeUptimeMs: Long = 0L
        private set

    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            inputSessionEpoch.incrementAndGet()
        }

        override fun onFinishInput() {
            inputSessionEpoch.incrementAndGet()
        }
    }

    @Inject lateinit var directRecordingCoordinator: DirectRecordingCoordinator
    @Inject internal lateinit var liveControlCoordinator: LiveControlCoordinator
    @Inject lateinit var toastEventTracker: ToastEventTracker
    @Inject lateinit var responseTimeTracker: ResponseTimeTracker
    @Inject lateinit var adbManager: AdbManager
    @Inject internal lateinit var wirelessAdbPairing: WirelessAdbPairing
    @Inject internal lateinit var skillRegistry: dagger.Lazy<com.alipay.pi.skill.SkillRegistry>
    @Inject lateinit var soloPiSettingsRepository: com.alipay.pi.data.repository.SoloPiSettingsRepository
    @Inject lateinit var testOperationGate: com.alipay.pi.testing.TestOperationGate

    private var imageTemplateCaptureOverlay: ImageTemplateCaptureOverlay? = null
    private var replayNodeHighlightOverlay: ReplayNodeHighlightOverlay? = null
    private var recordingActionOverlay: RecordingActionOverlay? = null
    private var replayControlOverlay: ReplayControlOverlay? = null

    companion object {
        private const val TAG = "AccessibilityCoreService"
        private const val SCREENSHOT_TIMEOUT_MS = 5_000L
        // FLAG_RETRIEVE_SCREENSHOT = 0x80 (API 30+, @hide in some SDK versions)
        private const val FLAG_RETRIEVE_SCREENSHOT = 0x80
        private val UI_TRANSITION_EVENTS = setOf(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_SELECTED, AccessibilityEvent.TYPE_VIEW_CLICKED
        )

        @Volatile
        var instance: AccessibilityCoreService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AccessibilityUiEventClock.connected(this)
        imageTemplateCaptureOverlay = ImageTemplateCaptureOverlay(
            service = this,
            adbFallbackExecutor = AdbFallbackExecutor(adbManager, this)
        )
        replayNodeHighlightOverlay = ReplayNodeHighlightOverlay(this)
        replayControlOverlay?.hide()
        replayControlOverlay = ReplayControlOverlay(this, testOperationGate)
        testOperationGate.activeReplayControls()?.let { replayControlOverlay?.show(it.token, it.targetPackage) }
        recordingActionOverlay?.destroy()
        recordingActionOverlay = RecordingActionOverlay(this, directRecordingCoordinator, skillRegistry).also { it.start() }

        // Ensure FLAG_RETRIEVE_SCREENSHOT is set at runtime.
        // Some OEM devices don't comply with the XML declaration,
        // so we set it explicitly to guarantee takeScreenshot() works.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val info = serviceInfo
            if (info != null && (info.flags and FLAG_RETRIEVE_SCREENSHOT == 0)) {
                info.flags = info.flags or FLAG_RETRIEVE_SCREENSHOT
                serviceInfo = info
                Log.i(TAG, "Added FLAG_RETRIEVE_SCREENSHOT to serviceInfo")
            }
        }

        Log.d(TAG, "onServiceConnected, flags=${serviceInfo?.flags}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        wirelessAdbPairing.observeSettings(event) { rootInActiveWindow }
        if (event.eventType in UI_TRANSITION_EVENTS) AccessibilityUiEventClock.changed(this)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            lastWindowChangeUptimeMs = maxOf(lastWindowChangeUptimeMs, event.eventTime.takeIf { it > 0 } ?: SystemClock.uptimeMillis())
            windowEpoch.incrementAndGet()
            recordingActionOverlay?.onWindowChanged()
        }
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
            event.parcelableData !is Notification
        ) {
            val text = event.text?.firstOrNull()?.toString()
            if (!text.isNullOrBlank()) {
                toastEventTracker.record(text, event.packageName?.toString())
                Log.d(TAG, "Captured toast event from ${event.packageName}")
            }
        }
        responseTimeTracker.onAccessibilityEvent(event)
        directRecordingCoordinator.onAccessibilityEvent(event)
        liveControlCoordinator.onAccessibilityEvent(event)
    }

    override fun onInterrupt() {
        directRecordingCoordinator.onAccessibilityDisconnected()
        liveControlCoordinator.onAccessibilityDisconnected()
        Log.w(TAG, "onInterrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AccessibilityUiEventClock.disconnected(this)
        directRecordingCoordinator.onAccessibilityDisconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityUiEventClock.disconnected(this)
        recordingActionOverlay?.destroy()
        recordingActionOverlay = null
        replayControlOverlay?.hide()
        replayControlOverlay = null
        directRecordingCoordinator.onAccessibilityDisconnected()
        liveControlCoordinator.onAccessibilityDisconnected()
        imageTemplateCaptureOverlay?.destroy()
        imageTemplateCaptureOverlay = null
        replayNodeHighlightOverlay?.destroy()
        replayNodeHighlightOverlay = null
        super.onDestroy()
        if (instance === this) instance = null
        Log.d(TAG, "onDestroy")
    }

    internal fun showImageTemplateCapture(
        caseId: String,
        stepId: String?,
        action: ImageTemplateAction,
        threshold: Double
    ): Boolean = imageTemplateCaptureOverlay?.show(caseId, stepId, action, threshold) == true

    internal fun showReplayControls(token: String, targetPackage: String?) { replayControlOverlay?.show(token, targetPackage) }
    internal fun hideReplayControls(token: String) { replayControlOverlay?.hide(token) }

    internal fun showReplayNodeHighlight(bounds: android.graphics.Rect): Boolean =
        replayNodeHighlightOverlay?.show(bounds) == true

    internal fun hideReplayNodeHighlight() {
        replayNodeHighlightOverlay?.hide()
    }

    /**
     * Dispatch a gesture via accessibility service.
     */
    fun performGesture(
        gesture: GestureDescription,
        callback: GestureResultCallback?,
        handler: android.os.Handler?
    ): Boolean {
        return dispatchGesture(gesture, callback, handler)
    }

    /**
     * Get the root node of the currently active window.
     */
    fun getActiveWindowRoot(displayId: Int = Display.DEFAULT_DISPLAY): AccessibilityNodeInfo? {
        if (displayId == Display.DEFAULT_DISPLAY) return rootInActiveWindow
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || displayId < 0) return null
        return windowsOnAllDisplays[displayId].orEmpty()
            .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .sortedByDescending { it.layer }
            .firstNotNullOfOrNull { it.root }
    }

    /**
     * Trigger system screenshot action (API 28+).
     */
    fun triggerScreenshot() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        }
    }

    /**
     * Take a screenshot asynchronously via accessibility API (API 30+).
     * Returns the screenshot as a Bitmap, or null on failure.
     */
    @Suppress("NewApi")
    suspend fun takeScreenshotAsync(displayId: Int = Display.DEFAULT_DISPLAY): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "takeScreenshot requires API 30+, current API: ${Build.VERSION.SDK_INT}")
            return null
        }
        if (displayId < 0) return null
        val service = this
        return awaitTimedScreenshotCallback(SCREENSHOT_TIMEOUT_MS, Bitmap::recycle) { complete ->
            service.takeScreenshot(
                displayId,
                service.mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val hardwareBuffer = screenshot.hardwareBuffer
                        try {
                            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                            } else {
                                Bitmap.wrapHardwareBuffer(hardwareBuffer, null)
                            }
                            if (bitmap != null) {
                                Log.d(TAG, "Screenshot captured: ${bitmap.width}x${bitmap.height}")
                                complete(bitmap)
                            } else {
                                Log.e(TAG, "Bitmap.wrapHardwareBuffer returned null")
                                complete(null)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to convert screenshot to bitmap", e)
                            complete(null)
                        } finally {
                            hardwareBuffer.close()
                            runCatching { screenshot.javaClass.getMethod("close").invoke(screenshot) }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val errorName = when (errorCode) {
                            1 -> "INTERNAL_ERROR"
                            2 -> "NO_ACCESSIBILITY_ACCESS"
                            3 -> "INTERVAL_TIME_SHORT"
                            4 -> "SECURE_WINDOW"
                            else -> "UNKNOWN($errorCode)"
                        }
                        Log.w(TAG, "takeScreenshot failed: $errorName (code=$errorCode)")
                        complete(null)
                    }
                }
            )
        }
    }

    /** Caller owns the returned software bitmap. The timestamp uses uptimeMillis. */
    @Suppress("NewApi")
    internal suspend fun takeTimedScreenshot(displayId: Int): TimedAccessibilityScreenshot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || displayId < 0) return null
        return awaitTimedScreenshotCallback(SCREENSHOT_TIMEOUT_MS, { it.bitmap.recycle() }) { complete ->
            takeScreenshot(displayId, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    var wrapped: Bitmap? = null
                    try {
                        wrapped = Bitmap.wrapHardwareBuffer(buffer,
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) screenshot.colorSpace else null)
                        val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        complete(copy?.let { TimedAccessibilityScreenshot(it, screenshot.timestamp) })
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to read timed screenshot", e)
                        complete(null)
                    } finally {
                        wrapped?.recycle()
                        buffer.close()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "Timed screenshot failed: $errorCode")
                    complete(null)
                }
            })
        }
    }
}

internal data class TimedAccessibilityScreenshot(val bitmap: Bitmap, val timestampMillis: Long)
