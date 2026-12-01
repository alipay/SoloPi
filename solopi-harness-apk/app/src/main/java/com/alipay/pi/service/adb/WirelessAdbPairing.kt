package com.alipay.pi.service.adb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.MainThread
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import com.alipay.pi.R
import com.alipay.pi.data.model.AdbEndpoint
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal enum class WirelessPairingStatus { IDLE, WAITING, PAIRING, CONNECTING, PAIRED, FAILED, EXPIRED }

/** Main-thread state shared by the setup page, Settings window observer and notification action. */
@MainThread
@Singleton
internal class WirelessAdbPairing @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager,
    private val discovery: AdbDeviceDiscovery,
) {
    private class Session(val readSettings: Boolean) {
        val token = UUID.randomUUID().toString()
        val expiresAt = SystemClock.elapsedRealtime() + SESSION_MS
        var port: Int? = null
        var discovery: Job? = null
        var expiry: Job? = null
        var work: Job? = null
        var reply: PendingIntent? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableStatus = MutableStateFlow(WirelessPairingStatus.IDLE)
    val status = mutableStatus.asStateFlow()
    private var session: Session? = null

    private val settingsPackage by lazy {
        runCatching {
            context.packageManager.resolveActivity(Intent(Settings.ACTION_SETTINGS), PackageManager.MATCH_SYSTEM_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()
    }

    fun begin(readSettings: Boolean, notify: Boolean) {
        if (!DeviceDebugSettings.supportsWireless ||
            mutableStatus.value in setOf(WirelessPairingStatus.PAIRING, WirelessPairingStatus.CONNECTING)) return
        cancel()
        val current = Session(readSettings)
        session = current
        mutableStatus.value = WirelessPairingStatus.WAITING
        current.expiry = scope.launch {
            delay(SESSION_MS)
            if (session === current && mutableStatus.value == WirelessPairingStatus.WAITING) {
                closeSession(current)
                mutableStatus.value = WirelessPairingStatus.EXPIRED
            }
        }
        if (notify && NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            showNotification(current, null)
            current.discovery = scope.launch {
                discovery.localPorts(WirelessAdbService.PAIRING).collect { ports ->
                    val port = ports.singleOrNull()
                    if (session === current && current.port != port) {
                        current.port = port
                        showNotification(current, port)
                    }
                }
            }
        }
    }

    fun submitManual(port: Int, code: String) {
        if (port !in 1..65535 || !PAIRING_CODE.matches(code)) return
        if (session == null) begin(readSettings = false, notify = false)
        session?.let { submit(it, port, code) }
    }

    fun submitNotification(token: String, value: String) {
        // Code security: a private notification action can only answer its own live pairing request.
        val current = session?.takeIf { it.token == token } ?: return
        val input = value.trim()
        val detectedPort = current.port
        if (PAIRING_CODE.matches(input) && detectedPort != null) {
            submit(current, detectedPort, input)
            return
        }
        val fields = PORT_AND_CODE.matchEntire(input)?.groupValues ?: return
        val port = fields[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        submit(current, port, fields[2])
    }

    fun observeSettings(event: AccessibilityEvent, activeRoot: () -> AccessibilityNodeInfo?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val current = waitingSession()?.takeIf { it.readSettings } ?: return
        val packageName = settingsPackage ?: return
        if (event.packageName?.toString() != packageName ||
            event.eventType !in SETTINGS_WINDOW_EVENTS) return
        val root = runCatching(activeRoot).getOrNull() ?: return
        try {
            // Code security: read only the pairing controls of the active system Settings window.
            if (root.packageName?.toString() != packageName || root.windowId != event.windowId) return
            val code = root.visibleText("$packageName:id/pairing_code")?.takeIf(PAIRING_CODE::matches) ?: return
            val address = root.visibleText("$packageName:id/ip_addr") ?: return
            val endpoint = runCatching { AdbEndpoint.parse(address) }.getOrNull() ?: return
            val ip = runCatching { InetAddresses.parseNumericAddress(endpoint.host) }.getOrNull() ?: return
            if (isLocalAdbAddress(ip)) submit(current, endpoint.port, code)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    private fun AccessibilityNodeInfo.visibleText(id: String): String? {
        val matches = runCatching { findAccessibilityNodeInfosByViewId(id) }.getOrNull() ?: return null
        return try {
            matches.filter { it.isVisibleToUser && !it.isPassword }.singleOrNull()?.text?.toString()?.trim()
        } finally {
            @Suppress("DEPRECATION")
            matches.forEach { it.recycle() }
        }
    }

    private fun waitingSession(): Session? = session?.takeIf {
        mutableStatus.value == WirelessPairingStatus.WAITING && SystemClock.elapsedRealtime() < it.expiresAt
    }

    private fun submit(current: Session, port: Int, code: String) {
        if (waitingSession() !== current) return
        mutableStatus.value = WirelessPairingStatus.PAIRING
        current.discovery?.cancel()
        current.expiry?.cancel()
        current.reply?.cancel()
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        current.work = scope.launch {
            val result = withTimeoutOrNull(12_000L) { adb.pair("localhost:$port", code) }
            if (session !== current) return@launch
            if (result is AdbResult.Success) {
                Log.d("WirelessAdbPairing", "Local pairing completed")
                mutableStatus.value = WirelessPairingStatus.CONNECTING
                adb.connectLocalWireless()
            }
            if (session !== current) return@launch
            session = null
            mutableStatus.value = if (result is AdbResult.Success) WirelessPairingStatus.PAIRED else WirelessPairingStatus.FAILED
        }
    }

    fun cancel() {
        session?.let(::closeSession)
        mutableStatus.value = WirelessPairingStatus.IDLE
    }

    private fun closeSession(current: Session) {
        session = null
        current.discovery?.cancel()
        current.expiry?.cancel()
        current.work?.cancel()
        current.reply?.cancel()
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    private fun showNotification(current: Session, port: Int?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, context.getString(R.string.setup_pair_channel), NotificationManager.IMPORTANCE_HIGH
        ))
        val reply = Intent(context, WirelessAdbPairingReceiver::class.java)
            .setAction(ACTION_REPLY)
            .setData(Uri.Builder().scheme("solopi-local-pair").appendPath(current.token).build())
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val hint = if (port == null) R.string.setup_pair_reply_with_port else R.string.setup_pair_code
        val replyAction = PendingIntent.getBroadcast(context, 0, reply, flags).also { current.reply = it }
        val action = NotificationCompat.Action.Builder(0, context.getString(R.string.setup_pair_action), replyAction)
            .addRemoteInput(RemoteInput.Builder(REPLY_KEY).setLabel(context.getString(hint)).build())
            .setAllowGeneratedReplies(false)
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle(context.getString(R.string.setup_pair_channel))
            .setContentText(context.getString(hint))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter((current.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(1))
            .addAction(action)
            .build()
        try { manager.notify(NOTIFICATION_ID, notification) } catch (_: SecurityException) { }
    }

    companion object {
        const val CHANNEL_ID = "local_wireless_pairing"
        const val ACTION_REPLY = "com.alipay.pi.adb.PAIR_LOCAL"
        const val REPLY_KEY = "local_pairing_code"
        private const val NOTIFICATION_ID = 4037
        private const val SESSION_MS = 120_000L
        private val PAIRING_CODE = Regex("[0-9]{6}")
        private val PORT_AND_CODE = Regex("([0-9]{1,5})\\s+([0-9]{6})")
        private val SETTINGS_WINDOW_EVENTS = setOf(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        )
    }
}

@AndroidEntryPoint
class WirelessAdbPairingReceiver : BroadcastReceiver() {
    @Inject internal lateinit var pairing: WirelessAdbPairing

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WirelessAdbPairing.ACTION_REPLY) return
        val token = intent.data?.lastPathSegment ?: return
        val input = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(WirelessAdbPairing.REPLY_KEY) ?: return
        if (input.length <= 24) pairing.submitNotification(token, input.toString())
    }
}
