package com.alipay.pi.ui.chat

internal fun followLatestAfterScroll(
    following: Boolean,
    consumedY: Float,
    fromUserInput: Boolean,
    isScrolling: Boolean,
    canScrollForward: Boolean,
): Boolean = when {
    !isScrolling -> following
    consumedY > 0f && fromUserInput -> false
    consumedY < 0f && !canScrollForward -> true
    else -> following
}

internal fun chatTailScrollTarget(
    following: Boolean,
    isScrolling: Boolean,
    canScrollForward: Boolean,
    itemCount: Int,
): Int? = (itemCount - 1).takeIf { following && !isScrolling && canScrollForward && itemCount > 1 }
