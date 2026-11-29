package com.alipay.pi.ui.chat

import kotlinx.coroutines.CompletableDeferred
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import com.alipay.pi.skill.ToolResult
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal enum class SecondaryReviewStage { BEFORE_INPUT, AFTER_FOCUS, ALREADY_FOCUSED, BEFORE_SEND, AFTER_SEND }

internal data class SecondaryReviewDetails(
    val stage: SecondaryReviewStage,
    val contact: String,
    val text: String,
    val pointX: Int? = null,
    val pointY: Int? = null,
) {
    init {
        require(contact.isNotBlank() && contact.length <= 200 && contact.none(Char::isISOControl))
        require(text.isNotBlank() && text.length <= 2_000 && text.none(Char::isISOControl))
        require((pointX == null) == (pointY == null))
    }
}

internal data class SecondaryReviewRequest(val id: Long, val image: ByteArray, val details: SecondaryReviewDetails)
internal data class SecondaryReviewDecision(val accepted: Boolean, val decidedAtUptimeMillis: Long)

/** One pending confirmation per chat turn; acceptance is not an action authorization. */
internal class SecondaryReviewCoordinator(
    private val lockStore: SecondarySendLockStore = VolatileSecondarySendLock,
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SecondaryReviewCoordinator> {
        private val UNRESOLVED_SEND_OBSERVATIONS = setOf(
            "secondary_screenshot", "secondary_read_screen_text", "secondary_get_ui_tree", "secondary_get_element",
            "secondary_find_image", "secondary_assert_image", "secondary_wait", "secondary_wait_for_element",
            "phone_screenshot", "phone_read_screen_text", "phone_get_ui_tree", "phone_get_element",
            "phone_find_image", "phone_assert_image", "phone_wait", "phone_wait_for_element",
        )
    }

    private data class Pending(val id: Long, val result: CompletableDeferred<SecondaryReviewDecision>)
    private var nextId = 0L
    private var pending: Pending? = null
    // A recreated host starts idle: user acknowledgement is allowed until a turn starts.
    private var available = false
    private var cleanup: (() -> Unit)? = null
    private var sendAttempted = false
    private val _sendUnresolved = MutableStateFlow(runCatching { lockStore.read() }.getOrDefault(true))
    val sendUnresolved = _sendUnresolved.asStateFlow()
    private var inputAttempted = false
    private var focusPending = false
    private var beforeSendImage: ByteArray? = null
    private val _request = MutableStateFlow<SecondaryReviewRequest?>(null)
    val request = _request.asStateFlow()

    suspend fun awaitConfirmation(image: ByteArray, details: SecondaryReviewDetails, timeoutMillis: Long = 60_000): SecondaryReviewDecision? {
        require(image.isNotEmpty() && timeoutMillis > 0)
        val current = synchronized(this) {
            if (!available) return null
            check(pending == null) { "A secondary display review is already pending" }
            Pending(++nextId, CompletableDeferred()).also {
                pending = it
                _request.value = SecondaryReviewRequest(it.id, image, details)
            }
        }
        return try {
            withTimeoutOrNull(timeoutMillis) { current.result.await() }
        } finally {
            synchronized(this) {
                if (pending === current) {
                    pending = null
                    _request.value = null
                }
            }
        }
    }

    fun respond(id: Long, accepted: Boolean) {
        synchronized(this) {
            pending?.takeIf { it.id == id }?.result?.complete(SecondaryReviewDecision(accepted, uptimeMillis()))
        }
    }

    fun installCleanup(action: () -> Unit): Boolean = synchronized(this) {
        if (!available || cleanup != null) false else { cleanup = action; true }
    }

    fun clearCleanup() {
        val action = synchronized(this) { beforeSendImage = null; focusPending = false; cleanup.also { cleanup = null } }
        action?.invoke()
    }

    fun setBeforeSendImage(image: ByteArray) = synchronized(this) { beforeSendImage = image }
    fun beforeSendImage(): ByteArray? = synchronized(this) { beforeSendImage }

    fun claimSend(): Boolean = synchronized(this) {
        if (!available || sendAttempted || _sendUnresolved.value) false
        else if (!runCatching { lockStore.write(true) }.getOrDefault(false)) false
        else { sendAttempted = true; _sendUnresolved.value = true; true }
    }

    fun confirmSend(): Boolean = synchronized(this) {
        if (!sendAttempted || !runCatching { lockStore.write(false) }.getOrDefault(false)) false
        else { _sendUnresolved.value = false; true }
    }

    fun acknowledgeUnresolvedSend() = synchronized(this) {
        if (!available && _sendUnresolved.value && runCatching { lockStore.write(false) }.getOrDefault(false)) {
            _sendUnresolved.value = false; sendAttempted = false
        }
    }

    fun blockUnresolvedSend(toolName: String, toolCallId: String): ToolResult? = synchronized(this) {
        when {
            _sendUnresolved.value && toolName !in UNRESOLVED_SEND_OBSERVATIONS -> ToolResult(toolCallId,
                "微信发送结果尚未确认，此操作未执行。请检查当前会话和消息；不要重复发送。", isError = true)
            focusPending && toolName !in UNRESOLVED_SEND_OBSERVATIONS && toolName !in setOf(
                "secondary_wechat_write_message", "secondary_wechat_cancel_prepared") -> ToolResult(toolCallId,
                "微信输入焦点等待核对，此操作未执行。请重新观察并核对输入框，或取消当前输入。", isError = true)
            else -> null
        }
    }

    fun markFocusPending(): Boolean = synchronized(this) {
        if (!available || focusPending || _sendUnresolved.value) false else { focusPending = true; true }
    }

    fun clearFocusPending() = synchronized(this) { focusPending = false }

    fun claimInput(): Boolean = synchronized(this) {
        if (!available || inputAttempted) false else { inputAttempted = true; true }
    }

    /** A stopped host cannot present or safely resolve any subsequent request. */
    fun stop() {
        val action = synchronized(this) {
            available = false
            pending?.result?.complete(SecondaryReviewDecision(false, uptimeMillis()))
            pending = null
            _request.value = null
            beforeSendImage = null
            focusPending = false
            cleanup.also { cleanup = null }
        }
        action?.invoke()
    }

    fun start() {
        clearCleanup()
        synchronized(this) {
            available = true
            if (!_sendUnresolved.value) sendAttempted = false
            inputAttempted = false
        }
    }

}
