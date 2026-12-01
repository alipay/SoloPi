package com.alipay.pi.service.adb

import android.content.Context
import android.os.Build
import android.provider.Settings

internal object DeviceDebugSettings {
    val supportsWireless: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun developerOptions(context: Context): Boolean? =
        readSwitch(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)

    fun usbDebugging(context: Context): Boolean? =
        readSwitch(context, Settings.Global.ADB_ENABLED)

    fun wirelessDebugging(context: Context): Boolean? =
        if (supportsWireless) readSwitch(context, "adb_wifi_enabled") else false

    private fun readSwitch(context: Context, name: String): Boolean? =
        runCatching { Settings.Global.getInt(context.contentResolver, name) != 0 }.getOrNull()
}
