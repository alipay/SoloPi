package com.alipay.pi.ui.chat

/** Screen-pixel coordinates, with exclusive right and bottom edges. */
internal data class ReviewRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val valid: Boolean get() = left < right && top < bottom

    fun contains(other: ReviewRect): Boolean = valid && other.valid &&
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    fun intersects(other: ReviewRect): Boolean = valid && other.valid &&
        left < other.right && other.left < right && top < other.bottom && other.top < bottom
}

/** These areas must be independently established by the caller for the current frame. */
internal data class SecondaryReviewRegions(val title: ReviewRect, val draft: ReviewRect)

/** Regions outside the independently confirmed draft. No area outside the draft is ignored. */
internal fun reviewRegionsOutsideDraft(app: ReviewRect, draft: ReviewRect): List<ReviewRect>? {
    if (!app.contains(draft) || app == draft) return null
    return listOf(
        ReviewRect(app.left, app.top, app.right, draft.top),
        ReviewRect(app.left, draft.bottom, app.right, app.bottom),
        ReviewRect(app.left, draft.top, draft.left, draft.bottom),
        ReviewRect(draft.right, draft.top, app.right, draft.bottom),
    ).filter { it.valid }.takeIf { it.isNotEmpty() }
}

internal fun reviewRegionsAllowed(
    app: ReviewRect,
    regions: SecondaryReviewRegions?,
    ime: List<ReviewRect>,
    otherWindows: List<ReviewRect>,
    hasPassword: Boolean,
): Boolean {
    if (regions == null || !app.valid || !app.contains(regions.title) || !app.contains(regions.draft) ||
        regions.title.intersects(regions.draft) || hasPassword || ime.size > 1 ||
        ime.any { !it.valid } || otherWindows.any { !it.valid }) return false
    if (otherWindows.any { it.intersects(app) }) return false
    return ime.none { it.intersects(regions.title) || it.intersects(regions.draft) }
}
