package com.alipay.pi.skill.builtin

internal enum class SecondaryWechatDraftAdoptionResult { READY, CHANGED, REVIEW_REJECTED, LOCKED }

/** Checks an existing draft without touching it; a send is separately guarded and dispatched. */
internal suspend fun validateWechatDraftAdoption(
    locked: () -> Boolean,
    current: suspend () -> Boolean,
    review: suspend () -> Boolean,
): SecondaryWechatDraftAdoptionResult {
    if (locked()) return SecondaryWechatDraftAdoptionResult.LOCKED
    if (!current()) return SecondaryWechatDraftAdoptionResult.CHANGED
    if (!review()) return SecondaryWechatDraftAdoptionResult.REVIEW_REJECTED
    if (locked()) return SecondaryWechatDraftAdoptionResult.LOCKED
    if (!current()) return SecondaryWechatDraftAdoptionResult.CHANGED
    return SecondaryWechatDraftAdoptionResult.READY
}
