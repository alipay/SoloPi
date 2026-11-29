package com.alipay.pi.service.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.util.Log
import android.widget.Toast

/**
 * BroadcastReceiver that sets the system clipboard when receiving a broadcast
 * with action [ACTION_SET_CLIPBOARD]. Used by [AdbFallbackExecutor] to inject
 * text into the clipboard via `am broadcast`, then simulate a paste keyevent.
 *
 * Usage via ADB shell:
 * ```
 * am broadcast -a com.alipay.pi.SET_CLIPBOARD --es text "Hello World"
 * input keyevent 279  # KEYCODE_PASTE
 * ```
 */
class ClipboardSetReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "ClipboardSetReceiver"
        const val ACTION_SET_CLIPBOARD = "com.alipay.pi.SET_CLIPBOARD"
        const val EXTRA_TEXT = "text"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SET_CLIPBOARD) return

        val text = intent.getStringExtra(EXTRA_TEXT) ?: return

        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("text", text)
            clipboard.setPrimaryClip(clip)
            Log.i(TAG, "Clipboard set: ${text.take(50)}${if (text.length > 50) "..." else ""}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to set clipboard", e)
            Toast.makeText(context, "Failed to set clipboard: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
}