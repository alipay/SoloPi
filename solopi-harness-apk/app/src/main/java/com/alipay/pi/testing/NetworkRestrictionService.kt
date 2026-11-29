package com.alipay.pi.testing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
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

@AndroidEntryPoint
class NetworkRestrictionService : Service() {
    @Inject lateinit var controller: NetworkRestrictionController

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operationMutex = Mutex()
    private var timeoutJob: Job? = null
    private var lastStartId = 0
    private var generation = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        startForegroundCompat(buildNotification("正在准备限时离线环境"))
        when (intent?.action) {
            ACTION_START -> startRestriction(
                intent.getStringExtra(EXTRA_TARGET_PACKAGE).orEmpty(),
                intent.getIntExtra(EXTRA_DURATION_SECONDS, 60)
            )
            ACTION_STOP -> stopRestriction("manual")
            else -> stopRestriction("invalid_command")
        }
        return START_NOT_STICKY
    }

    private fun startRestriction(targetPackage: String, durationSeconds: Int) {
        val runGeneration = ++generation
        timeoutJob?.cancel()
        scope.launch {
            val state = runCatching {
                operationMutex.withLock {
                    if (runGeneration != generation) return@withLock null
                    controller.start(targetPackage, durationSeconds)
                }
            }.getOrElse { error ->
                if (runGeneration != generation) return@launch
                updateNotification(error.message ?: "限时离线启动失败")
                delay(750L)
                if (runGeneration == generation) {
                    stopForegroundCompat()
                    stopSelf(lastStartId)
                }
                return@launch
            } ?: return@launch
            if (runGeneration != generation) return@launch
            if (!state.active) {
                updateNotification(state.error ?: "限时离线启动失败")
                delay(750L)
                if (runGeneration == generation) {
                    stopForegroundCompat()
                    stopSelf(lastStartId)
                }
                return@launch
            }
            updateNotification("设备网络已关闭，将在 ${durationSeconds} 秒后恢复")
            timeoutJob = scope.launch {
                delay(((state.endsAtMs ?: System.currentTimeMillis()) - System.currentTimeMillis()).coerceAtLeast(1L))
                stopRestriction("duration_elapsed", runGeneration)
            }
        }
    }

    private fun stopRestriction(reason: String, expectedGeneration: Long? = null) {
        if (expectedGeneration != null && expectedGeneration != generation) return
        val stopGeneration = ++generation
        timeoutJob?.cancel()
        timeoutJob = null
        scope.launch {
            val state = operationMutex.withLock {
                if (stopGeneration != generation) return@withLock null
                controller.stop(reason)
            } ?: return@launch
            if (stopGeneration != generation) return@launch
            if (state.restorePending) {
                updateNotification("网络恢复失败，将在下次启动时重试")
                delay(2_000L)
            }
            if (stopGeneration != generation) return@launch
            stopForegroundCompat()
            stopSelf(lastStartId)
        }
    }

    override fun onDestroy() {
        timeoutJob?.cancel()
        if (controller.state.value.active || controller.state.value.restorePending) {
            val reason = NetworkRestrictionStopPolicy.serviceDestroyReason(controller.state.value)
            runBlocking(Dispatchers.IO) {
                operationMutex.withLock { controller.stop(reason) }
            }
        }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "网络环境限制", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(content: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_close_clear_cancel)
            .setContentTitle("SoloPi-AI 限时离线")
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun updateNotification(content: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(content))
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

    companion object {
        private const val CHANNEL_ID = "network_restriction_channel"
        private const val NOTIFICATION_ID = 4004
        private const val ACTION_START = "com.alipay.pi.performance.NETWORK_RESTRICTION_START"
        private const val ACTION_STOP = "com.alipay.pi.performance.NETWORK_RESTRICTION_STOP"
        private const val EXTRA_TARGET_PACKAGE = "target_package"
        private const val EXTRA_DURATION_SECONDS = "duration_seconds"

        fun start(context: Context, targetPackage: String, durationSeconds: Int) {
            val intent = Intent(context, NetworkRestrictionService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
                .putExtra(EXTRA_DURATION_SECONDS, durationSeconds)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, NetworkRestrictionService::class.java).setAction(ACTION_STOP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }
}
