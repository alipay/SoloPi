package com.alipay.pi.testing

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.adb.AdbManager
import java.io.Closeable

/** Short-lived local touch capture; only a verified release time leaves this object. */
internal class ManualResponseTouchCapture private constructor(
    private val adb: AdbManager,
    private val targetPackage: String,
    firstFrameElapsedMs: Long,
    private val controlAvailable: () -> Boolean,
    private val overlapsControl: (List<RawTouchParser.Point>) -> Boolean,
    private val onMarker: (Long) -> Unit,
    private val onFailure: () -> Unit
) : Closeable {
    private val marker = ManualResponseMarker(firstFrameElapsedMs)
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var stream: RawTouchEventStream? = null
    private var closed = false

    private fun gesture(gesture: RawTouchParser.Gesture, rotation: Int, display: Display) {
        val uptime = SystemClock.uptimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        handler.post {
            synchronized(lock) {
                if (closed) return@post
                val service = AccessibilityCoreService.instance
                if (!adb.isLocalConnected || display.rotation != rotation || service == null || !controlAvailable()) {
                    failLocked()
                    return@post
                }
                if (overlapsControl(gesture.windowCheckPoints)) return@post
                // Code security: a window switch during a gesture invalidates the captured time even if the target is no longer active.
                if (service.lastWindowChangeUptimeMs >= gesture.startedAtUptimeMs) {
                    failLocked()
                    return@post
                }
                val safe = RawTouchWindowSafety.permitsManualTiming(service, targetPackage, gesture.windowCheckPoints)
                if (!safe) {
                    val root = service.rootInActiveWindow
                    val targetIsActive = try { root?.packageName?.toString() == targetPackage } finally { root?.recycle() }
                    if (targetIsActive || root == null) failLocked()
                    return@post
                }
                val timestamp = marker.accept(gesture.startedAtUptimeMs, gesture.durationMs, uptime, elapsed, safe)
                if (timestamp != null) {
                    closed = true
                    stream?.close()
                    stream = null
                    onMarker(timestamp)
                } else failLocked()
            }
        }
    }

    private fun failed() = handler.post { synchronized(lock) { if (!closed) failLocked() } }

    private fun failLocked() {
        closed = true
        marker.close()
        stream?.close()
        stream = null
        onFailure()
    }

    override fun close() = synchronized(lock) {
        closed = true
        marker.close()
        stream?.close()
        stream = null
    }

    companion object {
        suspend fun open(
            context: Context, adb: AdbManager, targetPackage: String, firstFrameElapsedMs: Long,
            controlAvailable: () -> Boolean, overlapsControl: (List<RawTouchParser.Point>) -> Boolean,
            onMarker: (Long) -> Unit, onFailure: () -> Unit
        ): ManualResponseTouchCapture {
            require(targetPackage.isNotBlank() && targetPackage != context.packageName)
            check(adb.isLocalConnected && AccessibilityCoreService.isRunning()) { "Local touch capture unavailable" }
            val device = (RawTouchDeviceProbe.discover(adb) as? RawTouchDeviceDiscovery.Result.Found)?.device
                ?: error("Touch device unavailable or ambiguous")
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                ?: error("Display unavailable")
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also(display::getRealMetrics)
            val rotation = display.rotation
            val mapper = RawTouchCoordinateProbe.discover(adb, device, metrics.widthPixels, metrics.heightPixels, rotation)
                ?: error("Touch mapping unavailable")
            val capture = ManualResponseTouchCapture(adb, targetPackage, firstFrameElapsedMs, controlAvailable, overlapsControl, onMarker, onFailure)
            val width = if (rotation % 2 == 0) metrics.widthPixels else metrics.heightPixels
            val height = if (rotation % 2 == 0) metrics.heightPixels else metrics.widthPixels
            val opened = RawTouchEventStream.open(adb, device, width, height, rotation, mapper,
                onGesture = { capture.gesture(it, rotation, display) },
                onSkipped = { capture.failed() }, onFailure = { capture.failed() })
            synchronized(capture.lock) {
                if (capture.closed || opened.state != RawTouchEventStream.State.RUNNING) {
                    opened.close()
                    error("Touch stream unavailable")
                }
                capture.stream = opened
            }
            return capture
        }
    }
}
