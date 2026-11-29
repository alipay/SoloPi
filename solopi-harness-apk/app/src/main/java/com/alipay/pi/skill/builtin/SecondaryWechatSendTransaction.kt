package com.alipay.pi.skill.builtin

import kotlinx.coroutines.CancellationException

internal enum class SecondaryWechatSendResult { CONFIRMED, REJECTED, CHANGED, ALREADY_ATTEMPTED, UNCERTAIN }
internal enum class SecondaryWechatSendStage {
    REVIEW_REJECTED, CURRENT_CHANGED, CLAIM_REJECTED, CLAIM_PERSISTED,
    GESTURE_STARTED, GESTURE_CALLBACK_COMPLETED, GESTURE_UNCONFIRMED,
    CONFIRM_STARTED, CONFIRM_PASSED, CONFIRM_NOT_PROVEN,
    ERROR_BEFORE_CLAIM, ERROR_AFTER_CLAIM, CANCELLED_BEFORE_CLAIM, CANCELLED_AFTER_CLAIM,
}

/** An accepted dispatch can have an uncertain outcome and is never repeated by this transaction. */
internal suspend fun runSecondaryWechatSend(
    review: suspend () -> Boolean,
    current: suspend () -> Boolean,
    claim: () -> Boolean,
    dispatch: suspend () -> Boolean,
    confirm: suspend () -> Boolean,
    cleanup: () -> Unit,
    onStage: (SecondaryWechatSendStage) -> Unit = {},
): SecondaryWechatSendResult {
    var claimed = false
    fun stage(value: SecondaryWechatSendStage) { runCatching { onStage(value) } }
    return try {
        if (!review()) { stage(SecondaryWechatSendStage.REVIEW_REJECTED); return SecondaryWechatSendResult.REJECTED }
        if (!current()) { stage(SecondaryWechatSendStage.CURRENT_CHANGED); return SecondaryWechatSendResult.CHANGED }
        if (!claim()) { stage(SecondaryWechatSendStage.CLAIM_REJECTED); return SecondaryWechatSendResult.ALREADY_ATTEMPTED }
        claimed = true
        stage(SecondaryWechatSendStage.CLAIM_PERSISTED)
        stage(SecondaryWechatSendStage.GESTURE_STARTED)
        if (!dispatch()) { stage(SecondaryWechatSendStage.GESTURE_UNCONFIRMED); return SecondaryWechatSendResult.UNCERTAIN }
        stage(SecondaryWechatSendStage.GESTURE_CALLBACK_COMPLETED)
        stage(SecondaryWechatSendStage.CONFIRM_STARTED)
        if (confirm()) {
            stage(SecondaryWechatSendStage.CONFIRM_PASSED)
            SecondaryWechatSendResult.CONFIRMED
        } else {
            stage(SecondaryWechatSendStage.CONFIRM_NOT_PROVEN)
            SecondaryWechatSendResult.UNCERTAIN
        }
    } catch (e: CancellationException) {
        stage(if (claimed) SecondaryWechatSendStage.CANCELLED_AFTER_CLAIM else SecondaryWechatSendStage.CANCELLED_BEFORE_CLAIM)
        throw e
    } catch (_: Exception) {
        stage(if (claimed) SecondaryWechatSendStage.ERROR_AFTER_CLAIM else SecondaryWechatSendStage.ERROR_BEFORE_CLAIM)
        if (claimed) SecondaryWechatSendResult.UNCERTAIN else SecondaryWechatSendResult.REJECTED
    } finally {
        cleanup()
    }
}
