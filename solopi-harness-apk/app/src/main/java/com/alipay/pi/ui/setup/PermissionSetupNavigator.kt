package com.alipay.pi.ui.setup

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import androidx.annotation.MainThread
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.alipay.pi.R
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.notification.NotificationListenerService
import com.alipay.pi.service.permission.CapabilityPermission
import com.alipay.pi.service.permission.CapabilityPermission.*
import dagger.hilt.android.qualifiers.ApplicationContext
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PermissionSetupNavigator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager,
) : Application.ActivityLifecycleCallbacks {
    private var foreground: WeakReference<Activity>? = null

    internal fun needsPermission(permission: CapabilityPermission): Boolean =
        permission.supported && !permission.isGranted(context, adb.isLocalConnected)

    internal fun blockedMessage(permission: CapabilityPermission): String {
        val localized = ContextCompat.getContextForLanguage(context)
        return localized.getString(R.string.permission_setup_blocked, localized.getString(permission.label))
    }

    @MainThread
    internal fun openMissing(permission: CapabilityPermission, requireWindowFocus: Boolean = false) {
        if (!needsPermission(permission)) return
        val activity = foreground?.get()?.takeUnless { it.isFinishing || it.isDestroyed } ?: return
        // Code security: only an in-app foreground action can show device permission settings.
        if (activity.window.decorView.display?.displayId != Display.DEFAULT_DISPLAY ||
            (requireWindowFocus && !activity.hasWindowFocus())) return
        activity.openPermissionSettings(permission)
    }

    override fun onActivityResumed(activity: Activity) {
        foreground = WeakReference(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (foreground?.get() === activity) foreground = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** Fixed system actions for this app's package and service, shared with manual settings. */
internal fun Context.openPermissionSettings(permission: CapabilityPermission, adbOnly: Boolean = true) {
    val packageUri = Uri.fromParts("package", packageName, null)
    val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
    when (permission) {
        ACCESSIBILITY -> openSetupSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), appDetails)
        LOCAL_ADB -> openSetupSettings(DeviceSetupActivity.intent(this, adbOnly))
        OVERLAY -> openSetupSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri), appDetails)
        NOTIFICATION_ACCESS -> {
            val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val listener = ComponentName(this, NotificationListenerService::class.java)
                openSetupSettings(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, listener.flattenToString()), list)
            } else openSetupSettings(list)
        }
        POST_NOTIFICATIONS -> {
            val app = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
                openSetupSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, CapabilityPermission.ASSISTANT_NOTIFICATION_CHANNEL), app, appDetails)
            } else openSetupSettings(app, appDetails)
        }
        LEGACY_STORAGE -> openSetupSettings(appDetails)
    }
}
