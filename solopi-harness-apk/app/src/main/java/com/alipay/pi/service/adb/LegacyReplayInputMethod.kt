package com.alipay.pi.service.adb

import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.EditorInfo
import android.view.KeyEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** System-bound, temporarily selected IME. Text stays in-process and is never broadcast. */
class LegacyReplayInputMethod : InputMethodService() {
    companion object {
        @Volatile private var instance: LegacyReplayInputMethod? = null

        internal suspend fun ready(packageName: String, before: String): Boolean =
            withContext(Dispatchers.Main.immediate) { instance?.verifiedConnection(packageName, before) != null }

        internal suspend fun replace(packageName: String, before: String, text: String): Boolean =
            withContext(Dispatchers.Main.immediate) { instance?.replaceCurrent(packageName, before, text) == true }

        internal suspend fun submit(packageName: String, text: String): Boolean =
            withContext(Dispatchers.Main.immediate) { instance?.submitCurrent(packageName, text) == true }
    }

    override fun onCreate() { super.onCreate(); instance = this }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        runCatching { LegacyImeRecovery.recoverAfterReboot(this) }
    }

    private fun verifiedConnection(packageName: String, before: String): android.view.inputmethod.InputConnection? {
        val editor = currentInputEditorInfo ?: return null
        if (editor.packageName != packageName) return null
        val inputClass = editor.inputType and InputType.TYPE_MASK_CLASS
        val variation = editor.inputType and InputType.TYPE_MASK_VARIATION
        if ((inputClass == InputType.TYPE_CLASS_TEXT && variation in setOf(
                InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
            (inputClass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)) return null
        val connection = currentInputConnection ?: return null
        val extracted = connection.getExtractedText(ExtractedTextRequest(), 0) ?: return null
        if (extracted.startOffset != 0 || extracted.text?.toString() != before) return null
        return connection
    }

    private fun replaceCurrent(packageName: String, before: String, text: String): Boolean {
        val connection = verifiedConnection(packageName, before) ?: return false
        if (!connection.beginBatchEdit()) return false
        return try {
            connection.setSelection(0, before.length) && connection.commitText(text, 1)
        } finally { connection.endBatchEdit() }
    }

    private fun submitCurrent(packageName: String, text: String): Boolean {
        val connection = verifiedConnection(packageName, text) ?: return false
        val action = (currentInputEditorInfo?.imeOptions ?: return false) and EditorInfo.IME_MASK_ACTION
        return when (action) {
            EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEND ->
                connection.performEditorAction(action)
            else -> connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)) &&
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
    }
}
