package com.alipay.pi.testing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.alipay.pi.R
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class PerformanceStressService : Service() {
    companion object {
        private const val CHANNEL_ID = "performance_stress_channel"
        private const val NOTIFICATION_ID = 4002
        private const val ACTION_START = "com.alipay.pi.performance.STRESS_START"
        private const val ACTION_STOP = "com.alipay.pi.performance.STRESS_STOP"
        private const val ACTION_ADJUST = "com.alipay.pi.performance.STRESS_ADJUST"
        private const val EXTRA_CPU_PERCENT = "cpu_percent"
        private const val EXTRA_CPU_WORKERS = "cpu_workers"
        private const val EXTRA_MEMORY_MB = "memory_mb"
        private const val EXTRA_DURATION_SECONDS = "duration_seconds"
        private const val EXTRA_LEASE = "stress_lease"
        internal val gate = StressSessionGate()

        fun start(context: Context, config: PerformanceStressConfig, adjustable: Boolean = false) {
            // Code security: reserve before queueing; concurrent callers cannot replace another session.
            val lease = gate.reserve(adjustable = adjustable) ?: error("A performance stress session is already active")
            try { startReserved(context, config, lease) } catch (error: Exception) {
                gate.release(lease.generation)
                throw error
            }
        }

        internal fun startReserved(context: Context, config: PerformanceStressConfig, lease: StressSessionGate.Lease) {
            check(gate.canStart(lease.generation)) { "Stress reservation is no longer active" }
            val intent = Intent(context, PerformanceStressService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_LEASE, lease.generation)
                .putExtra(EXTRA_CPU_PERCENT, config.cpuPercent)
                .putExtra(EXTRA_CPU_WORKERS, config.cpuWorkers)
                .putExtra(EXTRA_MEMORY_MB, config.memoryMb)
                .putExtra(EXTRA_DURATION_SECONDS, config.durationSeconds)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) = stop(context, null)

        internal fun stop(context: Context, expectedGeneration: Long?) {
            val lease = gate.requestStop(generation = expectedGeneration) ?: error("No matching performance stress session is active")
            try { stopReserved(context, lease) } catch (error: Exception) {
                gate.undoStop(lease.generation)
                throw error
            }
        }

        internal fun adjust(context: Context, generation: Long, config: PerformanceStressConfig) {
            // Code security: only the captured local lease can be reconfigured.
            val lease = gate.current()
            check(lease?.adjustable == true && lease.generation == generation && gate.canStart(generation))
            context.startService(Intent(context, PerformanceStressService::class.java)
                .setAction(ACTION_ADJUST)
                .putExtra(EXTRA_LEASE, generation)
                .putExtra(EXTRA_CPU_PERCENT, config.cpuPercent)
                .putExtra(EXTRA_CPU_WORKERS, config.cpuWorkers)
                .putExtra(EXTRA_MEMORY_MB, config.memoryMb))
        }

        internal fun stopReserved(context: Context, lease: StressSessionGate.Lease) {
            check(gate.isStopping(lease.generation)) { "Stress stop is no longer active" }
            val intent = Intent(context, PerformanceStressService::class.java).setAction(ACTION_STOP)
                .putExtra(EXTRA_LEASE, lease.generation)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }

    @Inject lateinit var controller: PerformanceStressController

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val operationMutex = Mutex()
    private var timeoutJob: Job? = null
    private var lastStartId: Int = 0
    private var activeLease: Long? = null
    @Volatile
    private var generation: Long = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val state = controller.state.value
        startForegroundCompat(buildNotification(if (state.active) notificationText(state) else "正在准备环境加压"))
        val lease = intent?.getLongExtra(EXTRA_LEASE, -1L) ?: -1L
        when (intent?.action) {
            ACTION_START -> if (gate.canStart(lease)) {
                lastStartId = startId
                activeLease = lease
                handleStart(intent)
            } else if (gate.isStopping(lease)) {
                // The stop may have been requested before Android delivered the start intent.
                lastStartId = startId
                activeLease = lease
                handleStop("manual")
            } else if (gate.current() == null) stopSelf(startId)
            ACTION_STOP -> if (gate.isStopping(lease)) {
                lastStartId = startId
                activeLease = lease
                handleStop("manual")
            } else if (gate.current() == null) stopSelf(startId)
            ACTION_ADJUST -> if (activeLease == lease && gate.current()?.adjustable == true && gate.canStart(lease)) {
                lastStartId = startId
                handleAdjust(intent, lease)
            } else if (gate.current() == null) stopSelf(startId)
            else -> if (gate.current() == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun handleAdjust(intent: Intent, lease: Long) {
        val runGeneration = generation
        scope.launch {
            val result = operationMutex.withLock {
                if (generation != runGeneration || !gate.canStart(lease)) return@withLock null
                val current = controller.state.value
                if (!current.active || (current.endsAtMs ?: 0) <= System.currentTimeMillis()) return@withLock null
                controller.adjust(intent.getIntExtra(EXTRA_CPU_PERCENT, 0),
                    intent.getIntExtra(EXTRA_CPU_WORKERS, 0), intent.getIntExtra(EXTRA_MEMORY_MB, 0))
            } ?: return@launch
            withContext(Dispatchers.Main) {
                if (generation != runGeneration || !gate.canStart(lease)) return@withContext
                if (result.active) updateNotification(notificationText(result))
                if (result.error != null) Toast.makeText(this@PerformanceStressService,
                    if (result.active) R.string.perf_stress_adjust_retained else R.string.perf_stress_adjust_released,
                    Toast.LENGTH_LONG).show()
                if (!result.active) handleStop("adjust_failed", runGeneration)
            }
        }
    }

    @Synchronized private fun handleStart(intent: Intent) {
        val config = PerformanceStressConfig(
            cpuPercent = intent.getIntExtra(EXTRA_CPU_PERCENT, 0),
            cpuWorkers = intent.getIntExtra(EXTRA_CPU_WORKERS, 0),
            memoryMb = intent.getIntExtra(EXTRA_MEMORY_MB, 0),
            durationSeconds = intent.getIntExtra(EXTRA_DURATION_SECONDS, 300)
        )
        val runGeneration = ++generation
        timeoutJob?.cancel()
        scope.launch {
            val state = operationMutex.withLock {
                if (runGeneration != generation) return@withLock null
                controller.start(config)
            } ?: return@launch
            if (runGeneration != generation) return@launch
            if (!state.active) {
                updateNotification(state.error ?: "环境加压启动失败")
                delay(500L)
                if (runGeneration == generation) {
                    stopForegroundCompat()
                    stopSelf(lastStartId)
                }
                return@launch
            }
            updateNotification(notificationText(state))
            timeoutJob = scope.launch {
                delay(state.endsAtMs!!.minus(System.currentTimeMillis()).coerceAtLeast(1L))
                handleStop("duration_elapsed", runGeneration)
            }
        }
    }

    @Synchronized private fun handleStop(reason: String, expectedGeneration: Long? = null) {
        if (expectedGeneration != null && expectedGeneration != generation) return
        val stopGeneration = ++generation
        timeoutJob?.cancel()
        timeoutJob = null
        scope.launch {
            operationMutex.withLock {
                if (stopGeneration != generation) return@withLock
                controller.stop(reason)
            }
            if (stopGeneration != generation) return@launch
            stopForegroundCompat()
            stopSelf(lastStartId)
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Android")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> handleStop("memory_pressure")
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> scope.launch {
                val state = controller.reduceMemoryByHalf("memory_pressure_reduced")
                if (state.active) updateNotification(notificationText(state))
            }
        }
    }

    override fun onDestroy() {
        timeoutJob?.cancel()
        scope.cancel()
        runBlocking(Dispatchers.Default) {
            operationMutex.withLock {
                if (controller.state.value.active) controller.stop("service_destroyed")
            }
        }
        activeLease?.let { gate.release(it) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notificationText(state: PerformanceStressState): String {
        val config = state.config ?: return "环境加压运行中"
        val cpu = if (config.cpuWorkers > 0) "CPU ${config.cpuWorkers} 核×${config.cpuPercent}%" else null
        val memory = if (state.allocatedMemoryMb > 0) "内存 ${state.allocatedMemoryMb} MiB" else null
        return listOfNotNull(cpu, memory).joinToString(" · ")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "环境加压", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(content: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("SoloPi-AI 环境加压")
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(content))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
    }
}
