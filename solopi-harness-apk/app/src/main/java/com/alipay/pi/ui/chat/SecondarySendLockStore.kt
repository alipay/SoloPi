package com.alipay.pi.ui.chat

import android.content.Context

internal interface SecondarySendLockStore {
    fun read(): Boolean
    fun write(unresolved: Boolean): Boolean
}

internal class SecondarySendPreferences(context: Context) : SecondarySendLockStore {
    private val prefs = context.getSharedPreferences("secondary_send_state", Context.MODE_PRIVATE)
    override fun read(): Boolean = prefs.getBoolean("unresolved", false)
    override fun write(unresolved: Boolean): Boolean = prefs.edit().putBoolean("unresolved", unresolved).commit()
}

internal object VolatileSecondarySendLock : SecondarySendLockStore {
    override fun read() = false
    override fun write(unresolved: Boolean) = true
}
