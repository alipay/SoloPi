package com.alipay.pi.testing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.alipay.pi.R
import com.alipay.pi.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

internal object ReplayNotification {
    private const val CHANNEL = "test_replay"
    private const val ID = 4005
    private const val ACTION = "com.alipay.pi.replay.STOP"
    private const val TOKEN = "execution_token"
    private var shownToken: String? = null

    fun isAvailable(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun settingsIntent(context: Context): Intent {
        val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL)
        return if (channel != null && NotificationManagerCompat.from(context).areNotificationsEnabled())
            Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CHANNEL)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
        else Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
    }

    @Synchronized fun show(context: Context, token: String) {
        val manager = NotificationManagerCompat.from(context)
        if (!isAvailable(context)) return
        val system = context.getSystemService(NotificationManager::class.java)
        system.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.replay_notification_channel), NotificationManager.IMPORTANCE_LOW))
        val open = Intent(context, MainActivity::class.java).setData(Uri.parse("solopi-replay://open"))
            .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val stop = Intent(context, ReplayStopReceiver::class.java).setAction(ACTION)
            .setData(Uri.Builder().scheme("solopi-replay").appendPath(token).build()).putExtra(TOKEN, token)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(context.getString(R.string.replay_notification_title))
            .setContentText(context.getString(R.string.replay_notification_text))
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, context.getString(R.string.test_case_cancel_run), PendingIntent.getBroadcast(context, 0, stop, PendingIntent.FLAG_IMMUTABLE))
            .build()
        try { manager.notify(ID, notification); shownToken = token } catch (_: SecurityException) { }
    }

    @Synchronized fun dismiss(context: Context, token: String) {
        if (shownToken != token) return
        NotificationManagerCompat.from(context).cancel(ID)
        shownToken = null
    }

    fun token(intent: Intent): String? = if (intent.action == ACTION) intent.getStringExtra(TOKEN)?.takeIf { it.isNotBlank() } else null
}

@AndroidEntryPoint
class ReplayStopReceiver : BroadcastReceiver() {
    @Inject lateinit var gate: TestOperationGate
    override fun onReceive(context: Context, intent: Intent) {
        ReplayNotification.token(intent)?.let(gate::cancelExecution)
    }
}
