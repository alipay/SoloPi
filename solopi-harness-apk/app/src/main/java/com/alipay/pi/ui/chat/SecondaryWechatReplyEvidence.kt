package com.alipay.pi.ui.chat

import com.alipay.pi.service.notification.secondaryWechatTextHash

/** Nicknames narrow the search. The caller still verifies the bound account before sending. */
internal fun <T> matchWechatReplyContact(candidates: List<T>, hint: String, nameOf: (T) -> String): T? {
    val wanted = normalizeWechatText(hint).lowercase()
    if (wanted.isEmpty()) return null

    val names = candidates.map { it to normalizeWechatText(nameOf(it)).lowercase() }
    val exact = names.filter { (_, name) -> matchesVisibleWechatName(name, wanted) }
    if (exact.isNotEmpty()) return exact.singleOrNull()?.first

    val contained = names.filter { (_, name) ->
        val fragment = if (name.length < wanted.length) name else wanted
        fragment.count(Char::isLetterOrDigit) >= 2 && (name.contains(wanted) || wanted.contains(name))
    }
    if (contained.isNotEmpty()) return contained.singleOrNull()?.first

    return names.singleOrNull { (_, name) ->
        val nameParts = nicknameParts(name)
        val wantedParts = nicknameParts(wanted)
        nameParts.any { actual -> wantedParts.any { expected -> differsByOneNicknameCharacter(actual, expected) } }
    }?.first
}

private fun nicknameParts(name: String): List<String> =
    listOf(name, name.substringBefore('('), name.substringAfterLast('(', "").removeSuffix(")")).distinct()

private fun differsByOneNicknameCharacter(first: String, second: String): Boolean {
    if (minOf(first.length, second.length) < 3 || kotlin.math.abs(first.length - second.length) > 1) return false
    if (first.length == second.length) return first.indices.count { first[it] != second[it] } == 1

    val longer = if (first.length > second.length) first else second
    val shorter = if (first.length > second.length) second else first
    val mismatch = shorter.indices.firstOrNull { shorter[it] != longer[it] } ?: return true
    return longer.regionMatches(mismatch + 1, shorter, mismatch, shorter.length - mismatch)
}

internal suspend fun wechatReplyPreviewRow(
    lines: List<WechatOcrLine>,
    app: ReviewRect,
    contact: String,
    expectedHash: String?,
    recognizeMarkerCrop: (suspend (ReviewRect) -> List<WechatOcrLine>?)? = null,
    recognizeSummaryCrop: (suspend (ReviewRect) -> List<WechatOcrLine>?)? = null,
    allowNicknameNavigation: Boolean = false,
    unavailable: (String) -> Unit = {},
): VisibleWechatRow? {
    fun reject(stage: String): Nothing? {
        unavailable(stage)
        return null
    }
    if (app.left != 0 || app.top != 0 || !app.valid) return reject("app_origin")
    fun chineseLines(source: List<WechatOcrLine>) = source.filter { it.engine == "CHINESE" }
        .map { VisibleWechatLine(it.text, it.bounds) }
    val textLines = chineseLines(lines)
    val viewport = visibleWechatListViewport(app.right, app.bottom, textLines)
        ?: rereadWechatListMarkers(app, recognizeMarkerCrop)?.let {
            visibleWechatListViewport(app.right, app.bottom, chineseLines(it))
        }
        ?: return reject("list_markers")
    val width = app.right - app.left
    // The list date can be missing from OCR. Use the text column and the preview directly
    // below the unique nickname as read-only navigation evidence.
    val titles = textLines.filter {
        viewport.contains(it.bounds) && it.text.trim().length in 1..100 &&
            it.bounds.left in (viewport.left + width / 10)..(viewport.left + width * 2 / 5) &&
            it.bounds.right < viewport.left + width * 3 / 4
    }
    fun previewsBelow(title: VisibleWechatLine, source: List<WechatOcrLine> = lines) = source.filter {
        viewport.contains(it.bounds) && it.bounds.top in title.bounds.bottom..(title.bounds.bottom + width / 10) &&
            kotlin.math.abs(it.bounds.left - title.bounds.left) <= width / 12
    }
    fun isPreview(line: WechatOcrLine) = expectedHash != null && secondaryWechatTextHash(line.text.trim()) == expectedHash
    val previewAnchors = titles.filter { title -> previewsBelow(title).any(::isPreview) }
    val matchedTitle = matchWechatReplyContact(titles, contact, VisibleWechatLine::text)
    val title = matchedTitle ?: run {
        if (titles.any { matchWechatReplyContact(listOf(it), contact, VisibleWechatLine::text) != null }) {
            return reject("nickname")
        }
        previewAnchors.singleOrNull() ?: return reject("nickname")
    }
    var aligned = previewsBelow(title)
    fun hasDraft(items: List<WechatOcrLine>) = items.any {
        normalizeWechatText(it.text).let { text -> text.startsWith("[草稿]") || text.startsWith("[Draft]", ignoreCase = true) }
    }
    if (hasDraft(aligned)) return reject("existing_draft")
    if (aligned.none(::isPreview) && matchedTitle != null && recognizeSummaryCrop != null) {
        val crop = ReviewRect(maxOf(viewport.left, title.bounds.left - width / 30), title.bounds.bottom,
            viewport.right, minOf(viewport.bottom, title.bounds.bottom + width / 10))
        if (viewport.contains(crop)) {
            val localized = previewsBelow(title, recognizeSummaryCrop(crop).orEmpty().filter { crop.contains(it.bounds) })
            if (hasDraft(localized)) return reject("existing_draft")
            aligned = aligned + localized
        }
    }
    val previews = if (expectedHash != null) aligned.filter(::isPreview) else aligned.filter {
        it.text.trim().let { text -> text.length in 1..500 && text.none(Char::isISOControl) &&
            !normalizeWechatText(text).startsWith('[') && !text.endsWith('…') && !text.endsWith("...") }
    }
    val preview = previews.firstOrNull() ?: run {
        // Code security: this only permits reading a candidate. Sending requires the bound account and exact incoming text.
        if (expectedHash != null && allowNicknameNavigation && matchedTitle != null) {
            return VisibleWechatRow(title.text, title.bounds, title.bounds)
        }
        return reject("summary")
    }
    if (previews.any { !it.bounds.intersects(preview.bounds) || it.text.trim() != preview.text.trim() } ||
        (expectedHash == null && aligned.any { !it.bounds.intersects(preview.bounds) }) ||
        aligned.any { it.bounds.bottom <= preview.bounds.top }) return reject("ambiguous_summary")
    return VisibleWechatRow(title.text, title.bounds,
        ReviewRect(viewport.left, title.bounds.top, viewport.right, preview.bounds.bottom),
        secondaryWechatTextHash(preview.text.trim()))
}

/** Additional check for a backlog scan, where no notification certifies the conversation's latest text. */
internal fun wechatBacklogAtVisibleTail(app: ReviewRect, draft: ReviewRect, line: ReviewRect,
                                        pixel: (Int, Int) -> Int): Boolean {
    if (!app.contains(draft) || !app.contains(line)) return false
    val width = app.right - app.left
    val gap = draft.top - line.bottom
    if (width < 300 || gap !in width * 3 / 100..width * 22 / 100) return false
    // Verify the incoming bubble fill to either side of the text. An avatar caption or a timestamp is not a message.
    val y = (line.top + line.bottom) / 2
    val inset = width / 110
    val left = line.left - inset
    val right = line.right + inset
    if (left < app.left || right >= app.right) return false
    val fill = pixel(left, y)
    val background = pixel(app.left + width / 100, y)
    val shade = fill and 255
    if (fill != pixel(right, y) || fill == background ||
        (fill shr 8 and 255) != shade || (fill shr 16 and 255) != shade) return false
    // A newer image, emoji, or outgoing bubble can be invisible to OCR. Scan the full chat width below this bubble.
    val step = maxOf(1, width / 180)
    val start = line.bottom + width * 5 / 100
    val end = draft.top - width * 2 / 100
    if (start >= end) return gap <= width * 7 / 100
    for (row in start until end step step) {
        val gutter = pixel(app.left + width / 100, row)
        if ((app.left + width / 10 until app.right - width / 10 step step).any { pixel(it, row) != gutter }) return false
    }
    return true
}

private suspend fun rereadWechatListMarkers(
    app: ReviewRect,
    recognizeCrop: (suspend (ReviewRect) -> List<WechatOcrLine>?)?,
): List<WechatOcrLine>? {
    if (recognizeCrop == null || app.right !in 1..32_768 || app.bottom !in 1..32_768) return null
    val header = app.copy(bottom = app.bottom / 6)
    val footer = app.copy(top = app.bottom * 4 / 5)
    if (!header.valid || !footer.valid) return null
    val top = recognizeCrop(header) ?: return null
    val bottom = recognizeCrop(footer) ?: return null
    return top.filter { header.contains(it.bounds) } + bottom.filter { footer.contains(it.bounds) }
}

internal fun wechatPrivateDetailsContactRegion(app: ReviewRect, titleBottom: Int = wechatTitleBand(app).bottom): ReviewRect {
    val width = app.right - app.left
    return ReviewRect(app.left, titleBottom, app.left + width / 5, minOf(app.bottom, titleBottom + width * 2 / 5))
}

internal fun wechatPrivateProfilePoint(
    lines: List<WechatOcrLine>, app: ReviewRect, verifiedDetailsContact: String? = null,
    unavailable: (String) -> Unit = {},
): Pair<Int, Int>? {
    fun reject(stage: String): Nothing? {
        unavailable(stage)
        return null
    }
    val width = app.right - app.left
    val header = wechatTitleBand(app)
    val titles = lines.filter {
        it.engine == "CHINESE" && header.contains(it.bounds) && normalizeWechatText(it.text) == "聊天信息"
    }
    if (titles.size > 1) return reject("details_header")
    val title = titles.singleOrNull()
    if (title == null && verifiedDetailsContact == null) return reject("details_header")
    val firstContact = wechatPrivateDetailsContactRegion(app, title?.bounds?.bottom ?: header.bottom)
    val labels = lines.filter {
        it.engine == "CHINESE" && firstContact.contains(it.bounds) && it.text.any(Char::isLetterOrDigit)
    }
    // Code security: the caller verifies the private details Activity and task before passing the nickname.
    val label = if (title == null) matchWechatReplyContact(labels, checkNotNull(verifiedDetailsContact), WechatOcrLine::text)
        else labels.singleOrNull()
    if (label == null) return reject("contact_label")
    val x = (label.bounds.left + label.bounds.right) / 2
    val y = label.bounds.top - width * 8 / 100
    return (x to y).takeIf { firstContact.contains(ReviewRect(x, y, x + 1, y + 1)) }
        ?: reject("avatar_bounds")
}

/** A sent reply must appear below the verified incoming bubble in the same chat. */
internal fun wechatReplyAppearedAfterIncoming(
    before: List<WechatOcrLine>, after: List<WechatOcrLine>, app: ReviewRect,
    beforeRegions: SecondaryReviewRegions, afterRegions: SecondaryReviewRegions,
    incoming: String, reply: String,
    sharesOutgoingBubble: (ReviewRect, ReviewRect) -> Boolean = { _, _ -> false },
    hasOutgoingBubbleFill: (ReviewRect) -> Boolean = { false },
    unavailable: (String) -> Unit = {},
): Boolean {
    fun reject(stage: String): Boolean {
        unavailable(stage)
        return false
    }
    if (!wechatEmptyDraftVisible(after, afterRegions.draft)) return reject("draft")
    val width = app.right - app.left
    fun normalizeReplyComparison(value: String, outgoing: Boolean) =
        if (outgoing) normalizeWechatOcrTypography(value) else normalizeWechatText(value)
    fun matching(lines: List<WechatOcrLine>, regions: SecondaryReviewRegions, text: String, outgoing: Boolean): List<ReviewRect> {
        val expected = normalizeReplyComparison(text, outgoing)
        val matches = lines.filter {
            val box = it.bounds
            app.contains(box) && box.top >= regions.title.bottom && box.bottom <= regions.draft.top &&
                (if (outgoing) box.right >= app.right - width / 4 &&
                    (box.left + box.right >= app.left + app.right ||
                        lines === before || hasOutgoingBubbleFill(box))
                 else box.left in (app.left + width / 10)..(app.left + width / 4)) &&
                normalizeReplyComparison(it.text, outgoing) == expected
        }
        val bounds = mutableListOf<ReviewRect>()
        matches.forEach { if (bounds.none(it.bounds::intersects)) bounds.add(it.bounds) }
        return bounds
    }
    val anchorBefore = latestSeparateBubble(matching(before, beforeRegions, incoming, outgoing = false))
        ?: return reject("baseline_incoming")
    val anchorAfter = latestSeparateBubble(matching(after, afterRegions, incoming, outgoing = false))
        ?: return reject("incoming")
    val beforeReplies = matching(before, beforeRegions, reply, outgoing = true)
    if (beforeReplies.any { it.top >= anchorBefore.bottom }) return reject("existing_reply")
    val afterReplies = matching(after, afterRegions, reply, outgoing = true).toMutableList()
    val expected = normalizeWechatOcrTypography(reply)
    val possibleLines = after.filter {
        val bounds = it.bounds
        app.contains(bounds) && bounds.top >= anchorAfter.bottom && bounds.bottom <= afterRegions.draft.top &&
            bounds.left >= app.left + width / 10
    }
    for (engineLines in possibleLines.groupBy { it.engine }.values) {
        val sorted = engineLines.sortedBy { it.bounds.top }
        for ((index, first) in sorted.withIndex()) {
            if (first.bounds.right < app.right - width / 4) continue
            var text = normalizeWechatOcrTypography(first.text)
            var previous = first.bounds
            var bubble = previous
            for (next in sorted.drop(index + 1).take(7)) {
                if (text.isEmpty() || text == expected || !expected.startsWith(text) ||
                    !sharesOutgoingBubble(previous, next.bounds)) break
                text += normalizeWechatOcrTypography(next.text)
                previous = next.bounds
                bubble = ReviewRect(minOf(bubble.left, previous.left), bubble.top,
                    maxOf(bubble.right, previous.right), previous.bottom)
                if (text == expected && afterReplies.none(bubble::intersects)) afterReplies.add(bubble)
            }
        }
    }
    return when (afterReplies.count { it.top >= anchorAfter.bottom }) {
        0 -> reject("outgoing_reply")
        1 -> true
        else -> reject("multiple_replies")
    }
}

/** A wide reply can extend left of center while its bubble is still right-aligned. */
internal fun wechatOutgoingBubbleFill(line: ReviewRect, app: ReviewRect, pixel: (Int, Int) -> Int): Boolean {
    if (!app.contains(line)) return false
    val width = app.right - app.left
    val left = line.left - width / 100
    val right = line.right + width / 100
    if (left < app.left || right >= app.right) return false
    val center = (line.top + line.bottom) / 2
    val fill = pixel(left, center)
    return fill == pixel(right, center) && isWechatOutgoingGreen(fill)
}

private fun isWechatOutgoingGreen(color: Int): Boolean {
    val red = color shr 16 and 255
    val green = color shr 8 and 255
    val blue = color and 255
    return green >= 125 && green - maxOf(red, blue) >= 22
}

/** A uniform green strip alongside two aligned lines identifies a single WeChat text bubble. */
internal fun wechatLinesShareOutgoingBubble(
    first: ReviewRect, next: ReviewRect, app: ReviewRect, pixel: (Int, Int) -> Int,
): Boolean {
    val width = app.right - app.left
    val gap = next.top - first.bottom
    if (!app.contains(first) || !app.contains(next) || gap !in -(width / 90)..width / 18 ||
        next.top <= (first.top + first.bottom) / 2 ||
        kotlin.math.abs(first.left - next.left) > width / 50) return false
    val left = minOf(first.left, next.left)
    val start = maxOf(app.left, left - width / 40)
    val end = left - maxOf(1, width / 160)
    if (start > end) return false
    return (start..end).any { x ->
        ((first.top + first.bottom) / 2..(next.top + next.bottom) / 2).all { y ->
            isWechatOutgoingGreen(pixel(x, y))
        }
    }
}

/** The notification must match the last visible left-side message. */
internal fun wechatLatestIncoming(
    lines: List<WechatOcrLine>,
    app: ReviewRect,
    regions: SecondaryReviewRegions,
    expectedHash: String,
    unavailable: (String) -> Unit = {},
): String? = wechatLatestIncomingLine(lines, app, regions, expectedHash, unavailable)?.text?.trim()

internal fun wechatLatestIncomingLine(
    lines: List<WechatOcrLine>,
    app: ReviewRect,
    regions: SecondaryReviewRegions,
    expectedHash: String,
    unavailable: (String) -> Unit = {},
): WechatOcrLine? {
    fun reject(stage: String): Nothing? {
        unavailable(stage)
        return null
    }
    val width = app.right - app.left
    if (!wechatRegionsPlausible(app, regions) || width <= 0) return reject("regions")
    val body = lines.filter {
        app.contains(it.bounds) && it.bounds.top > regions.title.bottom && it.bounds.bottom <= regions.draft.top &&
            it.bounds.left in (app.left + width / 10)..(app.right - width / 10)
    }
    val matches = body.filter { secondaryWechatTextHash(it.text.trim()) == expectedHash }
    if (matches.isEmpty()) return reject("message_text")
    val latest = latestSeparateBubble(matches.map { it.bounds }) ?: return reject("duplicate_text")
    val candidate = matches.first { it.bounds == latest }
    if (matches.any { it.text.trim() != candidate.text.trim() }) return reject("message_text")
    if (candidate.bounds.left > app.left + width / 4 || candidate.bounds.right > app.right - width / 4 ||
        candidate.bounds.top < regions.draft.top - width) return reject("bubble_position")
    if (body.any { it.bounds.top >= candidate.bounds.bottom && !it.bounds.intersects(candidate.bounds) }) {
        return reject("newer_text")
    }
    return candidate
}

/** Locate the full-width separator between the conversation and the editor toolbar. */
internal fun wechatConversationBottom(app: ReviewRect, draft: ReviewRect, pixel: (Int, Int) -> Int): Int? {
    if (!app.contains(draft)) return null
    val width = app.right - app.left
    if (width < 300 || draft.top - app.top < width / 10) return null
    val columns = (1..19).map { app.left + width * it / 20 }
    val gutter = app.left + width / 100
    fun brightness(color: Int): Int? {
        val r = color shr 16 and 255
        val g = color shr 8 and 255
        val b = color and 255
        return g.takeIf { maxOf(r, g, b) - minOf(r, g, b) <= 4 }
    }
    val toolbar = pixel(gutter, draft.top - 2)
    val toolbarShade = brightness(toolbar) ?: return null
    for (y in draft.top - 3 downTo draft.top - width * 6 / 100) {
        if (pixel(gutter, y + 1) != toolbar) continue
        val divider = pixel(gutter, y)
        val chat = pixel(gutter, y - 1)
        val dividerShade = brightness(divider) ?: continue
        val chatShade = brightness(chat) ?: continue
        if (dividerShade >= minOf(toolbarShade, chatShade) - 3 || kotlin.math.abs(toolbarShade - chatShade) < 4) continue
        if (columns.all { pixel(it, y) == divider && pixel(it, y - 1) == chat && pixel(it, y + 1) == toolbar }) {
            return y
        }
    }
    return null
}

/** Find the end of the chat content, ignoring only a contiguous, uniform bottom margin. */
internal fun wechatConversationContentEnd(app: ReviewRect, separator: Int, pixel: (Int, Int) -> Int): Int? {
    val width = app.right - app.left
    if (width < 300 || separator !in (app.top + width / 5)..<app.bottom) return null
    val marginLimit = separator - width * 14 / 100
    val right = app.right - width / 60
    val background = pixel(app.left, separator - 1)
    for (y in separator - 1 downTo marginLimit) {
        if ((app.left until right).any { pixel(it, y) != background }) {
            return (y + 1).takeIf { separator - it >= width / 100 }
        }
    }
    return null
}

/** Isolate the latest incoming text from the draft and left-side avatars for an OCR reread. */
internal fun wechatRecentIncomingCrop(app: ReviewRect, regions: SecondaryReviewRegions, separator: Int): ReviewRect? {
    if (!wechatRegionsPlausible(app, regions) || separator > regions.draft.top) return null
    val width = app.right - app.left
    val crop = ReviewRect(
        app.left + width * 14 / 100,
        maxOf(regions.title.bottom, separator - width * 24 / 100),
        app.right - width * 14 / 100,
        separator,
    )
    return crop.takeIf(app::contains)
}

/** Compare the entire conversation below the proven message except the scrollbar gutter. */
internal fun wechatIncomingBand(
    app: ReviewRect, regions: SecondaryReviewRegions, bubble: ReviewRect, conversationBottom: Int? = null,
    contentEnd: Int? = null,
): ReviewRect? {
    val width = app.right - app.left
    val bottom = conversationBottom ?: regions.draft.top
    if (bottom > regions.draft.top || regions.draft.top - bottom > width * 6 / 100) return null
    if (contentEnd != null && (conversationBottom == null || contentEnd > bottom || bottom - contentEnd > width * 14 / 100)) return null
    val band = app.copy(top = bubble.top, bottom = contentEnd ?: bottom,
        right = app.right - if (conversationBottom != null) width / 60 else 0)
    return band.takeIf {
        wechatRegionsPlausible(app, regions) && band.top > regions.title.bottom &&
            app.contains(band) && band.contains(bubble) && band.bottom - band.top in 1..width
    }
}

/** Separate older matches by vertical order. Overlapping boxes can be the same OCR line. */
private fun latestSeparateBubble(bounds: List<ReviewRect>): ReviewRect? {
    val latest = bounds.maxByOrNull { it.top } ?: return null
    return latest.takeIf { bounds.all { it.bottom <= latest.top || latest.intersects(it) } }
}
