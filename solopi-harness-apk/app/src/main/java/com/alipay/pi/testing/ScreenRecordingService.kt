package com.alipay.pi.testing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.alipay.pi.R
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import com.alipay.pi.service.accessibility.ShellArgument
import com.alipay.pi.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@AndroidEntryPoint
class ScreenRecordingService : Service() {
    @Inject lateinit var repository: ScreenRecordingRepository
    @Inject lateinit var adb: com.alipay.pi.service.adb.AdbManager
    @Inject lateinit var analyzer: ScreenRecordingAnalyzer

    private class EncoderStartException(cause: Exception) : Exception(cause)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeSessionId: String? = null
    private var activeStartId: Int = 0
    private var startedElapsedRealtimeMs: Long = 0L
    private var recordingMarked = false
    private var outputFile: File? = null
    private var encoder: ScreenVideoEncoder? = null
    private var relay: ScreenFrameRelay? = null
    private var startupJob: Job? = null
    private var durationJob: Job? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var finalizing = false
    private var manualOverlay: ManualResponseOverlay? = null
    private var manualCapture: ManualResponseTouchCapture? = null
    private var manualMarkerJob: Job? = null
    private var manualMonitorJob: Job? = null
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!finalizing) {
                stopRecording(
                    status = ScreenRecordingStatus.INTERRUPTED,
                    reason = "projection_stopped",
                    errorCode = "projection_stopped",
                    errorMessage = "Android stopped the MediaProjection session"
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(buildNotification("正在准备屏幕录制"))
        if (activeSessionId != null || finalizing) activeStartId = startId
        when (intent?.action) {
            ACTION_START -> handleStart(intent, startId)
            ACTION_STOP -> handleStop(intent, startId)
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent, startId: Int) {
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        if (activeSessionId != null || finalizing) {
            val currentId = activeSessionId
            scope.launch {
                if (sessionId.isNotBlank() && sessionId != currentId) {
                    repository.markFailed(sessionId, "already_recording", "Another screen recording is already active")
                }
            }
            return
        }
        val session = repository.getSession(sessionId)
        val projectionData = intent.projectionData()
        if (session?.status != ScreenRecordingStatus.STARTING || projectionData == null) {
            scope.launch {
                if (session?.status == ScreenRecordingStatus.STARTING && projectionData == null) {
                    repository.markFailed(sessionId, "invalid_projection_data", "MediaProjection permission data is missing")
                }
                stopForegroundCompat()
                stopSelf(startId)
            }
            return
        }

        activeSessionId = sessionId
        activeStartId = startId
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val config = session.config.validated()
                val size = recordingSize(config)
                val file = repository.createVideoFile(sessionId)
                if (file.exists() && !file.delete()) error("Cannot replace existing recording artifact")
                outputFile = file
                val capture = withContext(Dispatchers.IO) {
                    val video = try {
                        ScreenVideoEncoder.open(
                            file, size.width, size.height, config.frameRate,
                            config.bitrateKbps?.times(1_000) ?: config.bitrateMbps * 1_000_000,
                            limitInputRate = false, // The relay controls the producer cadence.
                            encoderName = config.encoderName
                        ) { reportCaptureFailure(sessionId, "encoder_failed") }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        throw EncoderStartException(error)
                    }
                    try {
                        video to ScreenFrameRelay.open(video.inputSurface, size.width, size.height, config.frameRate) {
                            reportCaptureFailure(sessionId, "frame_relay_failed")
                        }
                    } catch (error: Throwable) {
                        video.finish()
                        throw error
                    }
                }
                encoder = capture.first
                relay = capture.second
                if (finalizing || activeSessionId != sessionId) return@launch
                val projectionManager = getSystemService(MediaProjectionManager::class.java)
                val projection = projectionManager.getMediaProjection(
                    intent.getIntExtra(EXTRA_RESULT_CODE, ActivityResultCode.OK),
                    projectionData
                ) ?: error("Android did not provide a MediaProjection instance")
                mediaProjection = projection
                projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
                val display = projection.createVirtualDisplay(
                    "SoloPi-AI-$sessionId",
                    size.width,
                    size.height,
                    resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    capture.second.inputSurface,
                    null,
                    Handler(Looper.getMainLooper())
                ) ?: error("Unable to create screen recording virtual display")

                virtualDisplay = display
                val firstPtsUs = withContext(Dispatchers.IO) { capture.first.awaitFirstFrame(FIRST_FRAME_WAIT_MS) }
                if (finalizing || activeSessionId != sessionId) return@launch
                checkNotNull(firstPtsUs) { "Screen recording produced no first frame" }
                val elapsedMinusMonotonicNs = SystemClock.elapsedRealtimeNanos() - System.nanoTime()
                val firstElapsedMs = (firstPtsUs * 1_000L + elapsedMinusMonotonicNs) / 1_000_000L
                val nowElapsedMs = SystemClock.elapsedRealtime()
                check(firstElapsedMs in (nowElapsedMs - FIRST_FRAME_WAIT_MS - 1_000L)..nowElapsedMs) {
                    "Invalid first frame clock"
                }
                startedElapsedRealtimeMs = firstElapsedMs
                repository.markRecording(
                    id = sessionId,
                    videoFile = file,
                    width = size.width,
                    height = size.height,
                    startedAtMs = System.currentTimeMillis() - (nowElapsedMs - firstElapsedMs),
                    startedElapsedRealtimeMs = startedElapsedRealtimeMs
                )
                recordingMarked = true
                if (finalizing || activeSessionId != sessionId) return@launch
                updateNotification("${config.name} · ${size.width}×${size.height}")
                config.coldStartTarget?.let { target ->
                    try {
                        measureColdLaunch(sessionId, target)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        stopRecording(ScreenRecordingStatus.FAILED, "cold_start_failed", "cold_start_failed",
                            getString(R.string.perf_cold_start_failed))
                    }
                }
                config.manualResponseTarget?.let { target ->
                    try {
                        val overlay = ManualResponseOverlay(this@ScreenRecordingService)
                        overlay.show { stopRecording(ScreenRecordingStatus.COMPLETED, "manual") }
                        manualOverlay = overlay
                        val generation = adb.localConnectionGeneration() ?: error("Local ADB unavailable")
                        val capture = ManualResponseTouchCapture.open(this@ScreenRecordingService, adb, target, firstElapsedMs,
                            controlAvailable = { manualOverlay?.isAvailable() == true },
                            overlapsControl = { points -> manualOverlay?.overlaps(points) ?: true },
                            onMarker = { timestamp ->
                                if (!finalizing && activeSessionId == sessionId) {
                                    manualMonitorJob?.cancel(); manualMonitorJob = null
                                    manualMarkerJob = scope.launch {
                                        try { repository.markAction(sessionId, timestamp, replaceExisting = false) }
                                        catch (_: Exception) { manualCaptureFailed(sessionId) }
                                    }
                                }
                            }, onFailure = { manualCaptureFailed(sessionId) })
                        if (finalizing || activeSessionId != sessionId) { capture.close(); return@launch }
                        manualCapture = capture
                        check(adb.localConnectionGeneration() == generation) { "Local ADB changed during setup" }
                        manualMonitorJob = scope.launch {
                            while (!finalizing && activeSessionId == sessionId) {
                                delay(500)
                                if (adb.localConnectionGeneration() != generation ||
                                    !com.alipay.pi.service.accessibility.AccessibilityCoreService.isRunning() ||
                                    manualOverlay?.isAvailable() != true) {
                                    manualCapture?.close(); manualCapture = null
                                    manualCaptureFailed(sessionId)
                                    break
                                }
                            }
                        }
                        val launch = packageManager.getLaunchIntentForPackage(target) ?: error("Target unavailable")
                        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        manualMonitorJob?.cancel(); manualMonitorJob = null
                        manualCapture?.close(); manualCapture = null
                        manualCaptureFailed(sessionId)
                    }
                }
                if (finalizing || activeSessionId != sessionId) return@launch
                durationJob = scope.launch {
                    val deadline = firstElapsedMs + config.maxDurationSeconds * 1_000L
                    delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                    if (activeSessionId == sessionId) stopRecording(ScreenRecordingStatus.COMPLETED, "max_duration")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to start screen recording", error)
                val encoderFailed = error is EncoderStartException
                val code = if (encoderFailed) "recording_encoder_failed" else "recording_start_failed"
                stopRecording(ScreenRecordingStatus.FAILED, code, code,
                    if (encoderFailed) getString(R.string.screen_record_encoder_unavailable)
                    else error.message ?: "Unable to start screen recording")
            }
        }
        startupJob = job
        job.start()
    }

    private suspend fun measureColdLaunch(sessionId: String, target: String): Unit = LocalPerformanceAdb(adb).use { local ->
        check(target != packageName)
        val launch = requireNotNull(packageManager.getLaunchIntentForPackage(target))
        val component = requireNotNull(launch.component)
        // Code security: use the package resolved by Android and keep the force-stop on the local transport.
        check(component.packageName == target)
        local.refresh()
        val endpoint = requireNotNull(local.endpoint)
        val overlay = ManualResponseOverlay(this)
        overlay.show { stopRecording(ScreenRecordingStatus.COMPLETED, "manual") }
        manualOverlay = overlay
        val stopped = withTimeoutOrNull(5_000) {
            if (finalizing || activeSessionId != sessionId || adb.localSamplingEndpoint() != endpoint) return@withTimeoutOrNull false
            local.shell("am force-stop --user current ${ShellArgument.quote(component.packageName)}") != null
        }
        check(stopped == true)
        // Let the consent animation and the stop control settle in the reference frames.
        delay(500)
        if (finalizing || activeSessionId != sessionId) return@use
        val dispatchedAt = SystemClock.elapsedRealtime()
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        repository.markAction(sessionId, dispatchedAt, replaceExisting = false)
        val resumed = withTimeoutOrNull(8_000) {
            var confirmed = false
            while (!finalizing && activeSessionId == sessionId && adb.localSamplingEndpoint() == endpoint) {
                val activity = local.shell("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'")
                    ?.let(PerformanceCollector::parseForegroundActivity)
                if (activity?.substringBefore('/') == target) {
                    confirmed = true
                    break
                }
                delay(200)
            }
            confirmed
        }
        if (!finalizing) check(resumed == true)
    }

    private fun reportCaptureFailure(sessionId: String, code: String) {
        Handler(Looper.getMainLooper()).post {
            if (activeSessionId == sessionId && !finalizing) {
                stopRecording(ScreenRecordingStatus.FAILED, code, code, "Screen recording pipeline failed")
            }
        }
    }

    private fun manualCaptureFailed(sessionId: String) {
        if (activeSessionId != sessionId || finalizing) return
        manualMonitorJob?.cancel(); manualMonitorJob = null
        manualOverlay?.showFailure()
        updateNotification(getString(com.alipay.pi.R.string.screen_record_manual_failed_stop))
    }

    private fun handleStop(intent: Intent, startId: Int) {
        val requestedId = intent.getStringExtra(EXTRA_SESSION_ID)
        val currentId = activeSessionId
        if (currentId == null) {
            scope.launch {
                stopForegroundCompat()
                stopSelf(startId)
            }
            return
        }
        if (!requestedId.isNullOrBlank() && requestedId != currentId) {
            updateNotification("屏幕录制进行中")
            return
        }
        activeStartId = startId
        stopRecording(ScreenRecordingStatus.COMPLETED, "manual")
    }

    private fun stopRecording(
        status: ScreenRecordingStatus,
        reason: String,
        errorCode: String? = null,
        errorMessage: String? = null
    ) {
        val sessionId = activeSessionId ?: return
        if (finalizing) return
        finalizing = true
        manualMonitorJob?.cancel(); manualMonitorJob = null
        manualCapture?.close(); manualCapture = null
        manualOverlay?.dismiss(); manualOverlay = null
        durationJob?.cancel()
        val stoppedAt = SystemClock.elapsedRealtime()
        scope.launch {
            startupJob?.join()
            startupJob = null
            manualMarkerJob?.join()
            manualMarkerJob = null
            val file = outputFile
            val duration = if (recordingMarked) (stoppedAt - startedElapsedRealtimeMs).coerceAtLeast(0L) else 0L
            val displayReleased = runCatching { virtualDisplay?.release() }
                .onFailure { Log.e(TAG, "Virtual display release failed", it) }.isSuccess
            virtualDisplay = null
            val currentRelay = relay
            val currentEncoder = encoder
            relay = null
            encoder = null
            val success = withContext(Dispatchers.IO) {
                val relayStopped = runCatching { currentRelay?.stop() == true }.getOrDefault(false)
                val encoded = runCatching { currentEncoder?.finish()?.successful == true }.getOrDefault(false)
                relayStopped && encoded
            }
            val callbackRemoved = runCatching { mediaProjection?.unregisterCallback(projectionCallback) }.isSuccess
            val projectionStopped = runCatching { mediaProjection?.stop() }.isSuccess
            mediaProjection = null
            val finished = success && recordingMarked && displayReleased && callbackRemoved && projectionStopped
            val failureCode = errorCode ?: if (!recordingMarked) "recording_stopped_before_start" else "encoder_stop_failed"
            try {
                val saved = withContext(Dispatchers.IO) {
                    repository.finish(
                        id = sessionId,
                        status = if (finished) status else ScreenRecordingStatus.FAILED,
                        stopReason = if (finished) reason else failureCode,
                        durationMs = duration,
                        videoFile = file,
                        errorCode = if (finished) errorCode else failureCode,
                        errorMessage = if (finished) errorMessage else errorMessage ?: if (!recordingMarked) {
                            "Screen recording stopped before its first frame was ready"
                        } else "Screen recording could not be finalized"
                    )
                }
                analyzer.analyzeFinishedMeasurement(saved)
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to persist screen recording result", error)
            } finally {
                activeSessionId = null
                outputFile = null
                stopForegroundCompat()
                stopSelf(activeStartId)
                scope.cancel()
            }
        }
    }

    private fun recordingSize(config: ScreenRecordingConfig): RecordingSize {
        if (config.outputWidth != null && config.outputHeight != null) return RecordingSize(config.outputWidth, config.outputHeight)
        val windowManager = getSystemService(WindowManager::class.java)
        val rawWidth: Int
        val rawHeight: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            rawWidth = bounds.width()
            rawHeight = bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val point = Point().also { windowManager.defaultDisplay.getRealSize(it) }
            rawWidth = point.x
            rawHeight = point.y
        }
        require(rawWidth > 0 && rawHeight > 0) { "Display dimensions are unavailable" }
        val scale = minOf(1.0, config.maxDimension.toDouble() / maxOf(rawWidth, rawHeight))
        return RecordingSize(encoderAligned(rawWidth * scale), encoderAligned(rawHeight * scale))
    }

    private fun encoderAligned(value: Double): Int =
        (value.roundToInt().coerceAtLeast(ENCODER_ALIGNMENT) / ENCODER_ALIGNMENT) * ENCODER_ALIGNMENT

    override fun onDestroy() {
        if (activeSessionId != null && !finalizing) {
            stopRecording(
                ScreenRecordingStatus.INTERRUPTED,
                "service_destroyed",
                "service_destroyed",
                "Screen recording service was destroyed"
            )
        } else if (activeSessionId == null) {
            scope.cancel()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "屏幕录制", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(content: String): android.app.Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("SoloPi-AI 屏幕录制")
            .setContentText(content)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        activeSessionId?.let { sessionId ->
            val stop = Intent(this, ScreenRecordingService::class.java).apply {
                action = ACTION_STOP
                data = android.net.Uri.Builder().scheme("solopi-recording").appendPath(sessionId).build()
                putExtra(EXTRA_SESSION_ID, sessionId)
            }
            builder.addAction(0, getString(com.alipay.pi.R.string.screen_record_stop),
                PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE))
        }
        return builder.build()
    }

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(content))
    }

    private fun startForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }

    @Suppress("DEPRECATION")
    private fun Intent.projectionData(): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
    } else {
        getParcelableExtra(EXTRA_PROJECTION_DATA)
    }

    private data class RecordingSize(val width: Int, val height: Int)

    companion object {
        private const val TAG = "ScreenRecordingService"
        private const val CHANNEL_ID = "screen_recording_channel"
        private const val NOTIFICATION_ID = 4003
        private const val ACTION_START = "com.alipay.pi.screenrecording.START"
        private const val ACTION_STOP = "com.alipay.pi.screenrecording.STOP"
        private const val EXTRA_SESSION_ID = "session_id"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_PROJECTION_DATA = "projection_data"
        private const val ENCODER_ALIGNMENT = 16
        private const val FIRST_FRAME_WAIT_MS = 5_000L

        fun start(
            context: Context,
            sessionId: String,
            resultCode: Int,
            projectionData: Intent
        ) {
            val intent = Intent(context, ScreenRecordingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_PROJECTION_DATA, projectionData)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context, sessionId: String? = null) {
            val intent = Intent(context, ScreenRecordingService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_SESSION_ID, sessionId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }

    private object ActivityResultCode {
        const val OK = -1
    }
}
