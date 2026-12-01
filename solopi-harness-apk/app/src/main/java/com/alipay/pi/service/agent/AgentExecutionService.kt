package com.alipay.pi.service.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.alipay.pi.ui.MainActivity
import com.alipay.pi.data.repository.SoloPiSettingsRepository
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.ui.chat.SecondaryReviewCoordinator
import com.alipay.pi.ui.chat.SecondaryReviewRequest
import com.alipay.pi.ui.chat.SecondaryTakeover
import com.alipay.pi.ui.chat.TakeoverAction
import com.alipay.pi.ui.chat.TakeoverPrompt
import com.alipay.pi.ui.chat.TakeoverStage
import com.alipay.pi.R
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Foreground service that keeps the app alive while the AI agent is executing.
 * Shows a persistent notification indicating the current agent state
 * (thinking, executing tools, etc.) so the user knows the app is
 * actively working even when it's in the background.
 *
 * Also hosts a shared [screenshotResultFlow] that screenshot operations
 * publish to asynchronously, decoupling screenshot capture from the
 * main agent loop.
 */
@AndroidEntryPoint
class AgentExecutionService : Service() {

    @Inject lateinit var displayManager: SecondaryDisplayManager
    @Inject lateinit var settingsRepository: SoloPiSettingsRepository
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    companion object {
        private const val TAG = "AgentExecutionService"
        private const val CHANNEL_ID = "agent_execution_channel"
        private const val NOTIFICATION_ID = 2001

        private class StopAction(val callback: () -> Unit, val token: String = UUID.randomUUID().toString())
        private var stopAction: StopAction? = null
        private val chatStatusVisible = MutableStateFlow(false)
        private val taskUsedTools = MutableStateFlow(false)
        internal fun setChatStatusVisible(visible: Boolean) {
            chatStatusVisible.value = visible
        }
        private val reviewCoordinator = MutableStateFlow<SecondaryReviewCoordinator?>(null)
        private var takeoverOwner: SecondaryTakeover? = null
        private val _takeoverPrompt = MutableStateFlow<TakeoverPrompt?>(null)
        internal val takeoverPrompt = _takeoverPrompt.asStateFlow()

        // All clients (chat, notification Activity and chat execution) run on the main thread.
        internal fun updateTakeover(owner: SecondaryTakeover, prompt: TakeoverPrompt?) {
            if (prompt == null && takeoverOwner !== owner) return
            takeoverOwner = owner.takeIf { prompt != null }
            _takeoverPrompt.value = prompt
            instance?.updateNotification(agentState.value)
        }

        internal fun respondTakeover(id: String, action: TakeoverAction): Boolean =
            takeoverOwner?.respond(id, action) == true

        internal fun clearTakeover(owner: SecondaryTakeover) = updateTakeover(owner, null)
        private val _overlayReviewId = MutableStateFlow<Long?>(null)
        internal val overlayReviewId = _overlayReviewId.asStateFlow()
        private val _overlayReviewResolvedId = MutableStateFlow<Long?>(null)
        internal val overlayReviewResolvedId = _overlayReviewResolvedId.asStateFlow()

        internal fun registerReviewCoordinator(coordinator: SecondaryReviewCoordinator) {
            coordinator.start()
            reviewCoordinator.value = coordinator
        }

        internal fun clearReviewCoordinator(coordinator: SecondaryReviewCoordinator) {
            if (reviewCoordinator.value === coordinator) reviewCoordinator.value = null
        }

        fun registerStopAction(action: () -> Unit) {
            stopAction = StopAction(action)
            taskUsedTools.value = false
        }

        fun clearStopAction(action: () -> Unit) {
            if (stopAction?.callback === action) stopAction = null
        }

        internal fun requestStop() { stopAction?.callback?.invoke() }

        internal fun requestStopFromNotification(token: String) {
            // Code security: the notification may outlive its task. Match the current registration before cancelling.
            stopAction?.takeIf { it.token == token }?.callback?.invoke()
        }

        // --- Service control ---

        fun start(context: Context) {
            val intent = Intent(context, AgentExecutionService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AgentExecutionService::class.java)
            context.stopService(intent)
        }

        // --- Agent state (process-wide, readable from anywhere) ---

        private val _agentState = MutableStateFlow(AgentState.IDLE)
        val agentState: StateFlow<AgentState> = _agentState.asStateFlow()
        private val overlayVisible = combine(agentState, chatStatusVisible, taskUsedTools) { state, inChat, usedTools ->
            state != AgentState.IDLE && (!inChat || usedTools)
        }.distinctUntilChanged()

        fun updateAgentState(state: AgentState) {
            if (state == AgentState.EXECUTING_TOOLS) taskUsedTools.value = true
            _agentState.value = state
            // Trigger notification update on the running service
            instance?.updateNotification(state)
            // Floating overlay updates automatically via StateFlow collection
        }

        // --- Screenshot result bus (async cache) ---

        private val _screenshotResultFlow = MutableStateFlow<ScreenshotResult?>(null)
        val screenshotResultFlow: StateFlow<ScreenshotResult?> = _screenshotResultFlow.asStateFlow()

        fun publishScreenshotResult(result: ScreenshotResult) {
            _screenshotResultFlow.value = result
        }

        fun clearScreenshotResult() {
            _screenshotResultFlow.value = null
        }

        private var instance: AgentExecutionService? = null
    }

    private var floatingOverlay: AgentFloatingOverlay? = null
    private var reviewOverlayEnabled = false
    private var overlayStartResolved = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        serviceScope.launch {
            settingsRepository.settingsFlow.collect { settings ->
                displayManager.setPreviewEnabled(settings.secondaryDisplayPreviewEnabled)
                reviewOverlayEnabled = settings.secondaryDisplayPreviewEnabled
                if (!reviewOverlayEnabled) {
                    floatingOverlay?.hideReview()
                    _overlayReviewId.value = null
                    if (overlayStartResolved) _overlayReviewResolvedId.value = reviewCoordinator.value?.request?.value?.id
                } else {
                    reviewCoordinator.value?.let { renderReview(it, it.request.value) }
                }
            }
        }
        serviceScope.launch {
            reviewCoordinator.collectLatest { coordinator ->
                try {
                    if (coordinator != null) coordinator.request.collect { request ->
                        renderReview(coordinator, request)
                    }
                } finally {
                    floatingOverlay?.hideReview()
                    _overlayReviewId.value = null
                    _overlayReviewResolvedId.value = null
                }
            }
        }
        Log.d(TAG, "AgentExecutionService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val state = agentState.value
        val notification = buildNotification(state)
        startForeground(NOTIFICATION_ID, notification)
        if (state == AgentState.IDLE) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Show floating overlay if permission is granted
        if (AgentFloatingOverlay.hasPermission(this)) {
            if (floatingOverlay == null) {
                val overlay = AgentFloatingOverlay(this)
                runCatching { overlay.show(agentState, displayManager.previewFrame, overlayVisible) }
                    .onSuccess {
                        floatingOverlay = overlay
                        reviewCoordinator.value?.let { coordinator -> renderReview(coordinator, coordinator.request.value) }
                    }
                    .onFailure { Log.w(TAG, "Unable to show floating window", it) }
            }
        } else {
            Log.w(TAG, "Overlay permission not granted, skipping floating window")
        }
        overlayStartResolved = true
        reviewCoordinator.value?.let { renderReview(it, it.request.value) }

        Log.d(TAG, "Service started as foreground")
        return START_NOT_STICKY
    }

    private fun renderReview(coordinator: SecondaryReviewCoordinator, request: SecondaryReviewRequest?) {
        if (!overlayStartResolved) return
        if (request != null && _overlayReviewId.value == request.id) return
        floatingOverlay?.hideReview()
        _overlayReviewId.value = null
        if (reviewOverlayEnabled && request != null && floatingOverlay?.showReview(request) { accepted ->
                coordinator.respond(request.id, accepted)
            } == true) {
            _overlayReviewId.value = request.id
        }
        _overlayReviewResolvedId.value = request?.id
    }

    override fun onDestroy() {
        reviewCoordinator.value?.stop()
        _overlayReviewId.value = null
        _overlayReviewResolvedId.value = null
        floatingOverlay?.hide()
        floatingOverlay = null
        serviceScope.cancel()
        instance = null
        _agentState.value = AgentState.IDLE
        super.onDestroy()
        Log.d(TAG, "AgentExecutionService destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // --- Notification ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AI Agent 执行状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示 AI 助手当前执行状态"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(state: AgentState): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(state.icon)
            .setContentTitle(state.title)
            .setContentText(if (state == AgentState.STOPPING) getString(R.string.chat_execution_stopping) else state.description)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (state != AgentState.IDLE && state != AgentState.STOPPING) stopAction?.let { action ->
            val intent = Intent(this, AgentStopReceiver::class.java)
                .setAction(AgentStopReceiver.ACTION)
                .setData(Uri.fromParts(AgentStopReceiver.SCHEME, action.token, null))
            val button = PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, getString(R.string.chat_stop_execution), button)
        }
        takeoverPrompt.value?.takeUnless { state == AgentState.STOPPING }?.let { prompt ->
            builder.setContentTitle(getString(R.string.takeover_title))
                .setContentText(getString(prompt.descriptionResource()))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            for ((action, label) in prompt.actions()) {
                val intent = Intent(this, AgentTakeoverActivity::class.java)
                    .setAction("com.alipay.pi.takeover.${action.name}.${prompt.id}")
                    .putExtra(AgentTakeoverActivity.PROMPT_ID, prompt.id)
                    .putExtra(AgentTakeoverActivity.COMMAND, action.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val button = PendingIntent.getActivity(this, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
                builder.addAction(0, getString(label), button)
            }
        }
        return builder.build()
    }

    private fun updateNotification(state: AgentState) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(state))
    }
}

class AgentStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION || intent.data?.scheme != SCHEME) return
        val token = intent.data?.schemeSpecificPart ?: return
        AgentExecutionService.requestStopFromNotification(token)
    }

    internal companion object {
        const val ACTION = "com.alipay.pi.agent.STOP_EXECUTION"
        const val SCHEME = "solopi-agent-stop"
    }
}

/**
 * Fine-grained agent execution state for UI and notification display.
 */
enum class AgentState(
    val title: String,
    val description: String,
    val icon: Int
) {
    IDLE(
        title = "SoloPi",
        description = "",
        icon = android.R.drawable.ic_dialog_info
    ),
    THINKING(
        title = "SoloPi 正在思考",
        description = "AI 正在分析和处理你的问题…",
        icon = android.R.drawable.ic_menu_compass
    ),
    EXECUTING_TOOLS(
        title = "SoloPi 正在执行操作",
        description = "AI 正在调用工具完成任务…",
        icon = android.R.drawable.ic_menu_manage
    ),
    WAITING_FOR_RESPONSE(
        title = "SoloPi 等待响应中",
        description = "正在等待模型返回结果…",
        icon = android.R.drawable.ic_menu_send
    ),
    STOPPING(
        title = "SoloPi",
        description = "",
        icon = android.R.drawable.ic_menu_close_clear_cancel
    )
}

/**
 * Screenshot result data class for async screenshot bus.
 * The screenshot is captured independently and published here;
 * the main agent loop reads from [AgentExecutionService.screenshotResultFlow].
 */
data class ScreenshotResult(
    val success: Boolean,
    val base64DataUri: String?,
    val method: String,
    val error: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)
