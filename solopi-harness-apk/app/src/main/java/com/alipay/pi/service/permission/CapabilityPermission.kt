package com.alipay.pi.service.permission

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import com.alipay.pi.R
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.notification.NotificationListenerService

/** The settings destinations that a local capability can request. */
enum class CapabilityPermission(val key: String, @StringRes val label: Int) {
    ACCESSIBILITY("accessibility", R.string.setup_accessibility_title),
    LOCAL_ADB("local_adb", R.string.setup_adb_title),
    OVERLAY("overlay", R.string.permission_setup_overlay),
    NOTIFICATION_ACCESS("notification_access", R.string.permission_setup_notification_access),
    POST_NOTIFICATIONS("post_notifications", R.string.permission_setup_post_notifications),
    LEGACY_STORAGE("legacy_storage", R.string.permission_setup_legacy_storage);

    internal val supported: Boolean
        get() = this != LEGACY_STORAGE || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    internal fun isGranted(context: Context, localAdbConnected: Boolean = false): Boolean = when (this) {
        ACCESSIBILITY -> {
            val service = ComponentName(context, AccessibilityCoreService::class.java)
            AccessibilityCoreService.isRunning() || Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty().split(':').any { ComponentName.unflattenFromString(it) == service }
        }
        LOCAL_ADB -> localAdbConnected
        OVERLAY -> Settings.canDrawOverlays(context)
        NOTIFICATION_ACCESS -> NotificationListenerService.isNotificationListenerEnabled(context)
        POST_NOTIFICATIONS -> NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(ASSISTANT_NOTIFICATION_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        LEGACY_STORAGE -> !supported || listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            .all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    internal companion object {
        const val ASSISTANT_NOTIFICATION_CHANNEL = "pi_ai_notifications"
    }
}
