package com.alipay.pi.testing

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.display.DisplayManager
import android.media.MediaMetadataRetriever
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private object ProbeClock { val changedElapsedMs = AtomicLong(0) }

/** Debug-only, permission-gated fixture. The system consent dialog is always required. */
class ScreenProjectionProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("secure", false)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        val fixture = PatternView()
        ProbeClock.changedElapsedMs.set(0)
        setContentView(fixture)
        if (savedInstanceState == null) {
            @Suppress("DEPRECATION")
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
        }
    }

    @Deprecated("Platform callback is sufficient for this debug-only fixture")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != RESULT_OK || data == null) {
            Log.e(TAG, "probe_denied")
            finish()
            return
        }
        val request = Intent(this, ScreenProjectionProbeService::class.java).putExtra("projection", data)
            .putExtra("secure", intent.getBooleanExtra("secure", false))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(request) else startService(request)
        Handler(Looper.getMainLooper()).postDelayed({ (window.decorView.findViewById<View>(android.R.id.content) as? android.view.ViewGroup)
            ?.getChildAt(0)?.let { (it as? PatternView)?.change() } }, 6_000)
    }

    private inner class PatternView : View(this) {
        private val paint = Paint()
        private var changed = false
        fun change() { ProbeClock.changedElapsedMs.set(SystemClock.elapsedRealtime()); changed = true; invalidate() }
        override fun onDraw(canvas: Canvas) {
            val colors = if (changed) intArrayOf(Color.WHITE, Color.BLACK, Color.MAGENTA, Color.CYAN)
                else intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
            for (i in 0..3) {
                paint.color = colors[i]
                val left = (i % 2) * width / 2f
                val top = (i / 2) * height / 2f
                canvas.drawRect(left, top, left + width / 2f, top + height / 2f, paint)
            }
        }
    }

    companion object { private const val TAG = "ScreenProjectionProbe" }
}

class ScreenProjectionProbeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) manager.createNotificationChannel(
            NotificationChannel("projection-probe", "Projection probe", NotificationManager.IMPORTANCE_LOW))
        @Suppress("DEPRECATION")
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, "projection-probe")
            else Notification.Builder(this)
        val built = notification.setSmallIcon(android.R.drawable.presence_video_online).setContentTitle("Projection test").build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(4817, built, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(4817, built)
        @Suppress("DEPRECATION")
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent?.getParcelableExtra("projection", Intent::class.java)
            else intent?.getParcelableExtra("projection")
        if (data == null) { stopSelf(startId); return START_NOT_STICKY }
        val secure = intent?.getBooleanExtra("secure", false) == true
        Thread({ runProbe(data, secure); stopSelf(startId) }, "projection-probe").start()
        return START_NOT_STICKY
    }

    private fun runProbe(data: Intent, secure: Boolean) {
        val file = File(cacheDir, "projection-probe-${UUID.randomUUID()}.mp4")
        var encoder: ScreenVideoEncoder? = null
        var relay: ScreenFrameRelay? = null
        var projection: MediaProjection? = null
        var display: android.hardware.display.VirtualDisplay? = null
        val callback = object : MediaProjection.Callback() { override fun onStop() { Log.i(TAG, "probe_projection_stopped") } }
        try {
            val failure = AtomicBoolean(false)
            encoder = ScreenVideoEncoder.open(file, 320, 640, 24, 500_000, limitInputRate = false) { failure.set(true) }
            relay = ScreenFrameRelay.open(encoder.inputSurface, 320, 640, 24) { failure.set(true) }
            val capture = checkNotNull(getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, data))
            projection = capture
            capture.registerCallback(callback, Handler(Looper.getMainLooper()))
            val beforeNs = System.nanoTime()
            display = capture.createVirtualDisplay("projection-probe", 320, 640, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, relay.inputSurface, null, Handler(Looper.getMainLooper()))
            check(display != null)
            val first = checkNotNull(encoder.awaitFirstFrame(5_000))
            check(first * 1_000 in beforeNs..System.nanoTime()) { "first timestamp not on monotonic clock" }
            val elapsedMinusMonotonicNs = SystemClock.elapsedRealtimeNanos() - System.nanoTime()
            val firstElapsedMs = (first * 1_000 + elapsedMinusMonotonicNs) / 1_000_000
            SystemClock.sleep(9_000)
            display.release(); display = null
            check(relay.stop()); relay = null
            val outcome = encoder.finish(); encoder = null
            check(outcome.successful && !failure.get()) { "candidate encoder failed" }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val duration = checkNotNull(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                check(duration in 8_400..10_000) { "unexpected duration $duration" }
                val before = checkNotNull(retriever.getFrameAtTime(3_000_000, MediaMetadataRetriever.OPTION_CLOSEST))
                val after = checkNotNull(retriever.getFrameAtTime(8_000_000, MediaMetadataRetriever.OPTION_CLOSEST))
                try {
                    val points = listOf(80 to 160, 240 to 160, 80 to 480, 240 to 480)
                    val colorsBefore = points.map { (x, y) -> before.getPixel(x, y) }
                    val colorsAfter = points.map { (x, y) -> after.getPixel(x, y) }
                    fun close(actual: Int, expected: Int) = kotlin.math.abs(Color.red(actual) - Color.red(expected)) < 70 &&
                        kotlin.math.abs(Color.green(actual) - Color.green(expected)) < 70 && kotlin.math.abs(Color.blue(actual) - Color.blue(expected)) < 70
                    if (secure) {
                        check((colorsBefore + colorsAfter).all { close(it, Color.BLACK) }) { "secure window was visible" }
                        Log.i(TAG, "probe_secure_pass duration_ms=$duration frames=${outcome.frames}")
                        return
                    }
                    check(colorsBefore.zip(listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)).all { close(it.first, it.second) }) {
                        "initial pattern mismatch: ${colorsBefore.map { Integer.toHexString(it) }}"
                    }
                    check(colorsAfter.zip(listOf(Color.WHITE, Color.BLACK, Color.MAGENTA, Color.CYAN)).all { close(it.first, it.second) }) {
                        "updated pattern mismatch: ${colorsAfter.map { Integer.toHexString(it) }}"
                    }
                    val changedAt = ProbeClock.changedElapsedMs.get()
                    check(changedAt > firstElapsedMs)
                    val expectedOffset = changedAt - firstElapsedMs
                    var observedOffset: Long? = null
                    for (ms in (expectedOffset - 500).coerceAtLeast(0)..(expectedOffset + 700) step 100) {
                        val frame = checkNotNull(retriever.getFrameAtTime(ms * 1_000, MediaMetadataRetriever.OPTION_CLOSEST))
                        try {
                            val pixel = frame.getPixel(80, 160)
                            if (Color.green(pixel) > 160 && Color.blue(pixel) > 160) { observedOffset = ms; break }
                        } finally { frame.recycle() }
                    }
                    check(observedOffset != null && kotlin.math.abs(observedOffset - expectedOffset) < 500) {
                        "action timestamp mismatch: expected=$expectedOffset observed=$observedOffset"
                    }
                    Log.i(TAG, "probe_pass duration_ms=$duration frames=${outcome.frames} action_expected_ms=$expectedOffset action_observed_ms=$observedOffset")
                } finally { before.recycle(); after.recycle() }
            } finally { retriever.release() }
        } catch (error: Throwable) {
            Log.e(TAG, "probe_failed", error)
        } finally {
            runCatching { display?.release() }
            runCatching { relay?.stop() }
            runCatching { encoder?.finish() }
            runCatching { projection?.unregisterCallback(callback) }
            runCatching { projection?.stop() }
            file.delete()
        }
    }

    companion object { private const val TAG = "ScreenProjectionProbe" }
}
