package com.alipay.pi.ui.chat

import com.alipay.pi.wechat.ObservedWechatContact

private val wechatIdValue = Regex("[a-zA-Z][a-zA-Z0-9_-]{5,63}")
private val inlineWechatId = Regex("""^微\s*信\s*号\s*[:：]\s*(${wechatIdValue.pattern})$""")
private val wechatIdLabel = Regex("""^微\s*信\s*号\s*[:：]\s*$""")
private val profileGenderGlyphs = setOf('♂', '♀', '&')

internal enum class WechatProfileReadFailure {
    INPUT, PRIVATE_ACTION, NAME, IDENTIFIER, CONFLICT, PROFILE_LAYOUT,
}

internal fun wechatContactProfileRegions(app: ReviewRect): List<ReviewRect> {
    val width = app.right - app.left
    val height = app.bottom - app.top
    val header = ReviewRect(app.left + width / 7, app.top + height / 14, app.right, app.top + height / 3)
    val actions = ReviewRect(app.left + width / 4, header.bottom, app.right - width / 4, app.top + height * 3 / 4)
    return listOf(header, actions)
}

/** Recognizes the user-selected profile. The caller separately establishes the activity and stable window. */
internal fun wechatContactFromProfile(
    lines: List<WechatOcrLine>,
    app: ReviewRect,
    requested: String,
    fromPrivateChat: Boolean = false,
    onFailure: (WechatProfileReadFailure) -> Unit = {},
): ObservedWechatContact? {
    fun unavailable(reason: WechatProfileReadFailure): Nothing? {
        onFailure(reason)
        return null
    }
    if (!app.valid || requested.isBlank()) return unavailable(WechatProfileReadFailure.INPUT)
    val width = app.right - app.left
    val height = app.bottom - app.top
    val (profileHeader, profileActions) = wechatContactProfileRegions(app)
    val privateAction = lines.any {
        // The message icon can be joined to its label as a leading ')' on this layout.
        profileActions.contains(it.bounds) && normalizeWechatText(it.text).removePrefix(")") == "发消息"
    }
    if (!privateAction && !fromPrivateChat) return unavailable(WechatProfileReadFailure.PRIVATE_ACTION)

    val header = lines.filter { profileHeader.contains(it.bounds) }
    // Code security: compare the captured identifier as ASCII without folding its letters or digits.
    val candidates = mutableListOf<Pair<String, ReviewRect>>()
    for (line in header) {
        val text = line.text.trim()
        val inline = inlineWechatId.matchEntire(text)
        if (inline != null) {
            candidates += inline.groupValues[1] to line.bounds
            continue
        }
        if (!wechatIdLabel.matches(text)) continue
        for (value in header) {
            val other = value.bounds
            val label = line.bounds
            val aligned = other.left >= label.right && other.left - label.right <= width / 14 &&
                other.top < label.bottom && label.top < other.bottom
            val ascii = value.text.trim()
            if (aligned && wechatIdValue.matches(ascii)) candidates += ascii to label
        }
    }
    val (id, idRow) = candidates.firstOrNull() ?: return unavailable(WechatProfileReadFailure.IDENTIFIER)
    if (candidates.any { (value, row) -> value != id || !row.intersects(idRow) }) {
        return unavailable(WechatProfileReadFailure.CONFLICT)
    }
    val observedNames = header.filter { wechatProfileNameMatches(it.text, requested) }
    if (observedNames.isEmpty()) {
        if (!fromPrivateChat) return unavailable(WechatProfileReadFailure.NAME)
        // The user has selected this private-chat profile. Surface a possible OCR discrepancy
        // in the confirmation dialog while still requiring the same unique ID and name row twice.
        val profileName = observedWechatNameAboveId(header, idRow, width, height)
            ?: return unavailable(WechatProfileReadFailure.NAME)
        return ObservedWechatContact(requested, id, profileName)
    }
    val nameRow = observedNames.first().bounds
    if (observedNames.any { !it.bounds.intersects(nameRow) }) return unavailable(WechatProfileReadFailure.CONFLICT)
    if (nameRow.bottom > idRow.top || idRow.top - nameRow.bottom > height / 12 ||
        kotlin.math.abs(nameRow.left - idRow.left) > width / 10) {
        return unavailable(WechatProfileReadFailure.PROFILE_LAYOUT)
    }
    return ObservedWechatContact(requested, id)
}

private fun observedWechatNameAboveId(
    header: List<WechatOcrLine>,
    idRow: ReviewRect,
    width: Int,
    height: Int,
): String? {
    val candidates = header.filter {
        it.engine == "CHINESE" && it.bounds.bottom <= idRow.top && idRow.top - it.bounds.bottom <= height / 12 &&
            kotlin.math.abs(it.bounds.left - idRow.left) <= width / 10 &&
            it.text.length in 1..200 && it.text.any(Char::isLetter) && it.text.none(Char::isISOControl)
    }
    val nearest = candidates.maxByOrNull { it.bounds.bottom } ?: return null
    return candidates.filter { it.bounds.intersects(nearest.bounds) }
        .map { it.text.trim() }.distinct().singleOrNull()
}

/** Only layout whitespace and a trailing profile icon are ignored. The account ID is checked separately. */
internal fun wechatProfileNameMatches(text: String, requested: String): Boolean {
    val value = normalizeWechatText(text)
    val wanted = normalizeWechatText(requested)
    return wanted.isNotEmpty() &&
        (value == wanted || (value.lastOrNull() in profileGenderGlyphs && value.dropLast(1) == wanted))
}
