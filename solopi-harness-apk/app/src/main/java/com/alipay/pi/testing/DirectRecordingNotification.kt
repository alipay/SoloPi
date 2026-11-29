package com.alipay.pi.testing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.alipay.pi.R
import com.alipay.pi.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal object DirectRecordingNotification {
    private const val CHANNEL = "direct_recording"
    private const val ID = 4004
    const val ACTION_STOP = "com.alipay.pi.direct_recording.STOP"
    const val EXTRA_ID = "recording_id"

    fun isAvailable(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun settingsIntent(context: Context): Intent {
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)
        return if (channel != null && NotificationManagerCompat.from(context).areNotificationsEnabled()) Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CHANNEL)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
        else Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
    }

    fun update(context: Context, recordingId: String?) {
        val manager = NotificationManagerCompat.from(context)
        if (recordingId == null) { manager.cancel(ID); return }
        if (!isAvailable(context)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.record_notification_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = Intent(context, MainActivity::class.java).putExtra("nav_tab", "record")
            .setData(Uri.parse("solopi-direct-recording://open"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val stop = Intent(context, DirectRecordingStopReceiver::class.java).apply {
            action = ACTION_STOP
            data = Uri.Builder().scheme("solopi-direct-recording").appendPath(recordingId).build()
            putExtra(EXTRA_ID, recordingId)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(context.getString(R.string.record_notification_title))
            .setContentText(context.getString(R.string.record_notification_text))
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, context.getString(R.string.record_stop), PendingIntent.getBroadcast(context, 0, stop, PendingIntent.FLAG_IMMUTABLE))
            .build()
        try { manager.notify(ID, notification) } catch (_: SecurityException) { /* Page stop remains available. */ }
    }
}

@AndroidEntryPoint
class DirectRecordingStopReceiver : BroadcastReceiver() {
    @Inject lateinit var recording: DirectRecordingCoordinator

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DirectRecordingNotification.ACTION_STOP) return
        val id = intent.getStringExtra(DirectRecordingNotification.EXTRA_ID)?.takeIf { it.isNotBlank() } ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try { recording.stopAndAwait(id) } finally { pending.finish() }
        }
    }
}
