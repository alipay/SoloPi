package com.alipay.pi.skill.builtin

import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.SecondaryReviewRegions
import com.alipay.pi.ui.chat.reviewRegionsAllowed

internal const val WECHAT_INPUT_POSITION_REOBSERVE = "input_position_reobserve_no_text_entered"
internal const val WECHAT_INPUT_POSITION_INVALID = "input_position_invalid_no_text_entered"

/** Offer one correction only for the visible keyboard geometry, not a changed or unknown window. */
internal fun wechatKeyboardTopForCorrection(
    app: ReviewRect,
    draft: ReviewRect,
    keyboards: List<ReviewRect>,
    point: ReviewRect,
): Int? {
    val keyboard = keyboards.singleOrNull() ?: return null
    return keyboard.top.takeIf {
        keyboard.valid && keyboard.top in (app.top + 1)..app.bottom &&
            keyboard.left <= app.left && keyboard.right >= app.right &&
            (keyboard.intersects(draft) || keyboard.intersects(point))
    }
}

/** Crop only a small bottom overlap with a full-width keyboard; all other overlap fails closed. */
internal fun visibleWechatDraftRegions(
    app: ReviewRect,
    original: SecondaryReviewRegions,
    ime: List<ReviewRect>,
    point: ReviewRect,
): SecondaryReviewRegions? {
    if (ime.size > 1 || !original.draft.valid) return null
    val draft = original.draft
    val keyboard = ime.singleOrNull()
    val visible = if (keyboard != null && keyboard.intersects(draft)) {
        if (!keyboard.valid || keyboard.left > draft.left || keyboard.right < draft.right ||
            keyboard.top <= draft.top || keyboard.bottom < draft.bottom) return null
        val removed = draft.bottom.toLong() - keyboard.top
        val height = draft.bottom.toLong() - draft.top
        if (removed * 3 > height || keyboard.top.toLong() - draft.top < 24) return null
        original.copy(draft = draft.copy(bottom = keyboard.top))
    } else original
    if (!visible.draft.contains(point) || !reviewRegionsAllowed(app, visible, ime, emptyList(), false)) return null
    return visible
}

/** An unchanged input epoch additionally needs a visible point and an empty, unchanged session. */
internal fun mayUseAlreadyFocusedInput(
    beforeEpoch: Long,
    afterEpoch: Long,
    hadValidSession: Boolean,
    emptyBeforeTouch: Boolean,
    stillSameSession: Boolean,
    pointVisible: Boolean,
    emptyAfterReview: Boolean,
): Boolean = beforeEpoch == afterEpoch && hadValidSession && emptyBeforeTouch && stillSameSession &&
    pointVisible && emptyAfterReview
