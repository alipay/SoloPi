package com.alipay.pi.service.adb

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.inputmethod.InputMethodManager

/** Records enough state to recover the previous keyboard when the device reboots mid-lease. */
internal object LegacyImeRecovery {
    private const val PREFS = "legacy_ime_recovery"
    private val component = Regex("^[A-Za-z0-9._]+/[A-Za-z0-9._]+$")
    @Volatile private var active = false

    @Synchronized fun begin(context: Context): String? {
        if (active) return null
        val previous = runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) }.getOrNull() ?: return null
        val boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
        if (!component.matches(previous) || boot < 0) return null
        val preferences = runCatching { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull() ?: return null
        val pending = preferences.getString("previous", null)
        val ours = "${context.packageName}/.service.adb.LegacyReplayInputMethod"
        // Do not overwrite the only recovery record while a previous unconfirmed lease is still selected.
        if (pending != null && pending != ours && previous == ours) return null
        val saved = runCatching { preferences.edit().putString("previous", previous).putInt("boot", boot).commit() }.getOrDefault(false)
        if (!saved) return null
        active = true
        return previous
    }

    @Synchronized fun finish(context: Context, restored: Boolean) {
        active = false
        if (restored) runCatching { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    @Synchronized fun recoverAfterReboot(service: LegacyReplayInputMethod) {
        if (active) return
        val preferences = service.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = preferences.getString("previous", null) ?: return
        val oldBoot = preferences.getInt("boot", -1)
        val boot = Settings.Global.getInt(service.contentResolver, Settings.Global.BOOT_COUNT, -1)
        if (oldBoot < 0 || boot < 0 || oldBoot == boot || !component.matches(previous)) return
        val ours = "${service.packageName}/.service.adb.LegacyReplayInputMethod"
        if (previous == ours) { preferences.edit().clear().commit(); return }
        if (Settings.Secure.getString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) != ours) return
        val manager = service.getSystemService(InputMethodManager::class.java)
        if (manager.enabledInputMethodList.none { it.id == previous }) return
        runCatching { service.switchInputMethod(previous) }.onSuccess {
            Handler(Looper.getMainLooper()).postDelayed({
                synchronized(this) {
                    if (!active && Settings.Secure.getString(service.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) == previous)
                        preferences.edit().clear().commit()
                }
            }, 500)
        }
    }
}
