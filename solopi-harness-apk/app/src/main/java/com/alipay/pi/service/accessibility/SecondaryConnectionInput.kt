package com.alipay.pi.service.accessibility

import android.accessibilityservice.InputMethod
import android.os.Build
import android.text.InputType
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** This identifies the reviewed window and input epoch, not an individual editor field. */
internal data class ConfirmedSecondaryInputTarget(
    val displayId: Int,
    val windowId: Int,
    val packageName: String,
    val inputEpoch: Long,
)

internal enum class SecondaryConnectionInputResult { VERIFIED, REJECTED, UNCERTAIN }

internal data class InputSurrounding(val text: String, val offset: Int, val selectionStart: Int, val selectionEnd: Int)

// Android editors may return -1 when the absolute offset is unknown. Callers must also
// inspect the visible draft; the unknown offset alone cannot prove a complete field value.
private fun supportedOffset(offset: Int): Boolean = offset == 0 || offset == -1

internal fun isEmptyEditor(value: InputSurrounding?): Boolean = value != null && value.text.isEmpty() &&
    supportedOffset(value.offset) && value.selectionStart == 0 && value.selectionEnd == 0

internal fun isExactEditor(value: InputSurrounding?, requested: String): Boolean = value != null &&
    supportedOffset(value.offset) && value.text == requested && value.selectionStart == requested.length &&
    value.selectionEnd == requested.length

internal fun isAllowedInputType(type: Int): Boolean {
    val variation = type and InputType.TYPE_MASK_VARIATION
    return type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && variation !in setOf(
        InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
    )
}

/** A failed write or a state change after commit is uncertain and must not be retried automatically. */
internal suspend fun runConfirmedConnectionInput(
    text: String,
    stillValid: suspend () -> Boolean,
    read: suspend () -> InputSurrounding?,
    commit: suspend (String) -> Unit,
    settle: suspend () -> Unit = {},
    timeoutMillis: Long = 5_000,
    onUncertain: () -> Unit = {},
): SecondaryConnectionInputResult {
    require(timeoutMillis > 0)
    if (text.isBlank() || text.length > 2_000 || text.any(Char::isISOControl)) return SecondaryConnectionInputResult.REJECTED
    val ready = try { withTimeoutOrNull(timeoutMillis) { stillValid() && isEmptyEditor(read()) && stillValid() } == true }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }
    if (!ready) return SecondaryConnectionInputResult.REJECTED
    currentCoroutineContext().ensureActive()
    var commitStarted = false
    fun uncertain(): SecondaryConnectionInputResult {
        if (commitStarted) runCatching { onUncertain() }
        return SecondaryConnectionInputResult.UNCERTAIN
    }
    return try {
        val result = withTimeoutOrNull(timeoutMillis) {
            currentCoroutineContext().ensureActive()
            commitStarted = true
            commit(text)
            settle()
            if (!stillValid()) SecondaryConnectionInputResult.UNCERTAIN
            else if (isExactEditor(read(), text) && stillValid()) SecondaryConnectionInputResult.VERIFIED
            else SecondaryConnectionInputResult.UNCERTAIN
        }
        if (result == null || result == SecondaryConnectionInputResult.UNCERTAIN) uncertain() else result
    } catch (e: CancellationException) {
        if (commitStarted) uncertain()
        throw e
    } catch (_: Exception) {
        uncertain()
    }
}

/**
 * Operates on the captured connection only. A caller must first establish that the reviewed
 * field is the focused editor; window and editor metadata alone cannot establish that identity.
 * The editor supplies its own surrounding text and can return incomplete or stale information.
 * Timeout cannot interrupt a synchronous Binder call that has not returned; callers must retain
 * the in-flight operation and must not retry merely because its result has not arrived.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal suspend fun inputConfirmedSecondaryConnection(
    target: ConfirmedSecondaryInputTarget,
    text: String,
    service: AccessibilityCoreService,
    input: InputMethod,
    editor: EditorInfo,
    connection: InputMethod.AccessibilityInputConnection,
    onUncertain: () -> Unit,
): SecondaryConnectionInputResult {
    if (target.displayId <= Display.DEFAULT_DISPLAY || target.windowId < 0 || target.packageName.isBlank()) {
        return SecondaryConnectionInputResult.REJECTED
    }
    suspend fun valid(): Boolean = withContext(Dispatchers.Main.immediate) {
        isConfirmedConnectionCurrent(service, input, editor, target)
    }
    suspend fun read(): InputSurrounding? = withContext(Dispatchers.IO) {
        val value = connection.getSurroundingText(2_001, 2_001, 0) ?: return@withContext null
        InputSurrounding(value.text.toString(), value.offset, value.selectionStart, value.selectionEnd)
    }
    return runConfirmedConnectionInput(text, ::valid, ::read, { value ->
        withContext(Dispatchers.IO) { connection.commitText(value, 1, null) }
    }, { delay(150) }, onUncertain = onUncertain)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun isConfirmedConnectionCurrent(
    service: AccessibilityCoreService,
    input: InputMethod,
    editor: EditorInfo,
    target: ConfirmedSecondaryInputTarget,
): Boolean {
    if (AccessibilityCoreService.instance !== service || service.inputSessionEpoch.get() != target.inputEpoch ||
        service.inputMethod !== input || !input.currentInputStarted || input.currentInputEditorInfo !== editor ||
        editor.packageName != target.packageName || !isAllowedInputType(editor.inputType) ||
        input.currentInputConnection == null) return false
    val windows = service.windowsOnAllDisplays[target.displayId].orEmpty()
        .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
    val window = windows.singleOrNull() ?: return false
    if (window.id != target.windowId || !window.isFocused) return false
    val root = window.root ?: return false
    try {
        if (root.windowId != target.windowId || root.packageName?.toString() != target.packageName) return false
    } finally { @Suppress("DEPRECATION") root.recycle() }
    val active = service.rootInActiveWindow ?: return false
    return try { active.windowId == target.windowId && active.packageName?.toString() == target.packageName }
    finally { @Suppress("DEPRECATION") active.recycle() }
}
