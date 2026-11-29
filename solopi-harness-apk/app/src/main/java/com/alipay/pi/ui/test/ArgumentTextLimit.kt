package com.alipay.pi.ui.test

/** Preserve existing oversized steps while preventing edits from increasing them further. */
internal object ArgumentTextLimit {
    fun update(current: String, proposed: String, limit: Int): String =
        if (proposed.length <= maxOf(limit, current.length)) proposed else current
}
