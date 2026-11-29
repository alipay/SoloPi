package com.alipay.pi.ui.chat

import java.text.Normalizer

internal data class WechatOcrLine(val text: String, val bounds: ReviewRect, val engine: String)

/** Bounded diagnostic codes contain no contact name, OCR text, coordinates, or message content. */
internal enum class WechatReviewDiagnostic(val code: String) {
    SCREEN_UNAVAILABLE("screen_unavailable"),
    FIRST_CAPTURE_UNAVAILABLE("first_capture_unavailable"),
    SECOND_CAPTURE_UNAVAILABLE("second_capture_unavailable"),
    WINDOW_CHANGED("window_changed"),
    POINT_UNAVAILABLE("point_unavailable"),
    FIRST_OCR_UNAVAILABLE("first_ocr_unavailable"),
    SECOND_OCR_UNAVAILABLE("second_ocr_unavailable"),
    REGIONS_UNAVAILABLE("regions_unavailable"),
    DRAFT_UNRECOGNIZED("draft_unrecognized_or_ambiguous"),
    TITLE_UNRECOGNIZED("contact_title_unrecognized_or_ambiguous"),
    INPUT_NOT_EMPTY("input_region_not_empty_or_ambiguous"),
    SEND_BUTTON_UNRECOGNIZED("send_button_unrecognized_or_ambiguous"),
    MESSAGE_EVIDENCE_UNAVAILABLE("message_evidence_or_voice_unavailable"),
    COUNTS_CHANGED("message_counts_changed"),
    HASH_UNAVAILABLE("screen_hash_unavailable"),
    HASH_CHANGED("screen_hash_changed"),
    BASELINE_UNAVAILABLE("baseline_unavailable"),
    CANDIDATE_UNCHANGED("candidate_missing_or_unchanged"),
    CONFIRMED("confirmed"),
}

internal enum class WechatEvidenceFrame { BEFORE_SEND, FIRST_AFTER, SECOND_AFTER }

/** Evaluates only visual evidence; the caller validates the window, title and input session. */
internal fun evaluateWechatAfterSendEvidence(
    before: List<WechatOcrLine>?, first: List<WechatOcrLine>, second: List<WechatOcrLine>,
    app: ReviewRect, regions: SecondaryReviewRegions, text: String, baselineImageAvailable: Boolean,
    samePixels: (WechatEvidenceFrame, WechatEvidenceFrame, List<ReviewRect>) -> Boolean?,
): WechatReviewDiagnostic {
    if (before == null || wechatVoiceModeVisible(first, regions.draft) || wechatVoiceModeVisible(second, regions.draft) ||
        !wechatNewMessageObserved(before, first, app, regions, text) ||
        !wechatNewMessageObserved(before, second, app, regions, text)) return WechatReviewDiagnostic.MESSAGE_EVIDENCE_UNAVAILABLE
    if (wechatMessageCounts(first, app, regions, text) != wechatMessageCounts(second, app, regions, text)) {
        return WechatReviewDiagnostic.COUNTS_CHANGED
    }
    val stable = reviewRegionsOutsideDraft(app, regions.draft) ?: return WechatReviewDiagnostic.REGIONS_UNAVAILABLE
    when (samePixels(WechatEvidenceFrame.FIRST_AFTER, WechatEvidenceFrame.SECOND_AFTER, stable)) {
        null -> return WechatReviewDiagnostic.HASH_UNAVAILABLE
        false -> return WechatReviewDiagnostic.HASH_CHANGED
        true -> Unit
    }
    if (!baselineImageAvailable) return WechatReviewDiagnostic.BASELINE_UNAVAILABLE
    val candidates = wechatMessageBounds(second, app, regions, text)
    if (candidates.none { candidate ->
            samePixels(WechatEvidenceFrame.BEFORE_SEND, WechatEvidenceFrame.SECOND_AFTER, listOf(candidate)) == false &&
                wechatStableMessageAnchors(before, second, app, regions, text, candidate).any { anchor ->
                    samePixels(WechatEvidenceFrame.BEFORE_SEND, WechatEvidenceFrame.SECOND_AFTER, listOf(anchor)) == true
                }
        }) return WechatReviewDiagnostic.CANDIDATE_UNCHANGED
    return WechatReviewDiagnostic.CONFIRMED
}

/** Map a magnified crop back to screen pixels, rejecting detections outside the crop. */
internal fun mapWechatTitleCropLine(line: WechatOcrLine, title: ReviewRect, scale: Int = 2): WechatOcrLine? {
    if (!title.valid || scale <= 0) return null
    val width = title.right.toLong() - title.left
    val height = title.bottom.toLong() - title.top
    val bounds = line.bounds
    if (!bounds.valid || bounds.left < 0 || bounds.top < 0 ||
        bounds.right.toLong() > width * scale || bounds.bottom.toLong() > height * scale) return null
    return line.copy(bounds = ReviewRect(
        title.left + bounds.left / scale, title.top + bounds.top / scale,
        title.left + (bounds.right - 1) / scale + 1, title.top + (bounds.bottom - 1) / scale + 1,
    ))
}

internal fun normalizeWechatText(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)

private fun normalizeWechatContact(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC).trim()

private fun List<WechatOcrLine>.inRegion(region: ReviewRect): List<WechatOcrLine> =
    filter { region.contains(it.bounds) && normalizeWechatText(it.text).isNotEmpty() }

private fun joinedByEngine(lines: List<WechatOcrLine>): Map<String, String> =
    lines.groupBy { it.engine }.mapValues { (_, items) ->
        items.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            .joinToString("") { normalizeWechatText(it.text) }
    }

/** Overlapping detections from the two recognizers are one visible label. */
private fun uniqueBounds(lines: List<WechatOcrLine>): Int {
    val groups = mutableListOf<ReviewRect>()
    lines.forEach { line -> if (groups.none { it.intersects(line.bounds) }) groups.add(line.bounds) }
    return groups.size
}

internal fun wechatTitleMatches(lines: List<WechatOcrLine>, title: ReviewRect, contact: String): Boolean {
    val expected = normalizeWechatContact(contact)
    if (expected.isEmpty()) return false
    val inTitle = lines.inRegion(title)
    if (inTitle.any { normalizeWechatText(it.text).matches(Regex(".*\\(\\d+\\).*")) }) return false
    val matches = inTitle.filter { normalizeWechatContact(it.text) == expected }
    return uniqueBounds(matches) == 1
}

internal fun wechatRegionsPlausible(app: ReviewRect, regions: SecondaryReviewRegions): Boolean =
    app.contains(regions.title) && app.contains(regions.draft) &&
        regions.title.bottom.toLong() <= app.top.toLong() + (app.bottom.toLong() - app.top) / 4 &&
        (regions.title.bottom.toLong() - regions.title.top) * 6 <= app.bottom.toLong() - app.top &&
        regions.draft.top.toLong() >= app.top.toLong() + (app.bottom.toLong() - app.top) / 3 &&
        (regions.draft.bottom.toLong() - regions.draft.top) * 4 <= app.bottom.toLong() - app.top &&
        (regions.draft.right.toLong() - regions.draft.left) * 4 >= app.right.toLong() - app.left

internal fun wechatVoiceModeVisible(lines: List<WechatOcrLine>, draft: ReviewRect): Boolean = lines.any {
    val text = normalizeWechatText(it.text)
    it.bounds.intersects(draft) && text.contains("按住") && text.contains("说话")
}

/** Only known empty-editor hints and a recognized caret may appear inside the input box. */
internal fun wechatEmptyDraftVisible(lines: List<WechatOcrLine>, draft: ReviewRect): Boolean {
    if (!draft.valid || wechatVoiceModeVisible(lines, draft)) return false
    val hints = setOf("", "可按住转文字", "输入消息", "输入文字", "请输入消息", "请输入文字")
    return lines.filter { it.bounds.intersects(draft) }.all {
        normalizeWechatText(it.text).removePrefix("|") in hints
    }
}

/** Corroborates WeChat's centered gray prompt when full-frame OCR misreads it. */
internal fun wechatCenteredEmptyDraftHint(
    lines: List<WechatOcrLine>, cropped: List<WechatOcrLine>, draft: ReviewRect, pixel: (Int, Int) -> Int,
): Boolean {
    val evidence = lines + cropped
    if (wechatVoiceModeVisible(evidence, draft)) return false
    val hint = cropped.singleOrNull {
        it.engine == "CHINESE" && normalizeWechatText(it.text) == "可按住转文字"
    }?.bounds ?: return false
    if (!draft.contains(hint)) return false
    if (kotlin.math.abs(hint.left + hint.right - draft.left - draft.right) > (draft.right - draft.left) / 4) return false
    val padding = maxOf(1, (hint.bottom - hint.top) / 2)
    val neighborhood = ReviewRect(hint.left - padding, maxOf(draft.top, hint.top - padding),
        hint.right + padding, minOf(draft.bottom, hint.bottom + padding))
    if (!draft.contains(neighborhood) || evidence.any {
            it.bounds.intersects(draft) && normalizeWechatText(it.text) != "|" && !neighborhood.contains(it.bounds)
        }) return false

    fun shade(color: Int): Int? {
        val red = color shr 16 and 255
        val green = color shr 8 and 255
        val blue = color and 255
        return green.takeIf { maxOf(red, green, blue) - minOf(red, green, blue) <= 3 }
    }
    val background = shade(pixel(neighborhood.left, (hint.top + hint.bottom) / 2)) ?: return false
    var contrast = 0
    for (y in hint.top until hint.bottom) {
        for (x in hint.left until hint.right) {
            val foreground = shade(pixel(x, y)) ?: return false
            contrast = maxOf(contrast, kotlin.math.abs(foreground - background))
        }
    }
    return contrast in 24..112
}

internal fun wechatDraftMatches(lines: List<WechatOcrLine>, draft: ReviewRect, text: String,
                               normalizeQuotationMarks: Boolean = false): Boolean {
    val read = wechatDraftTextByEngine(lines, draft)
    val expected = if (normalizeQuotationMarks) normalizeWechatOcrTypography(text) else normalizeWechatText(text)
    return expected.isNotEmpty() && read.values.any {
        (if (normalizeQuotationMarks) normalizeWechatOcrTypography(it) else it) == expected
    }
}

internal fun normalizeWechatOcrTypography(value: String): String = buildString {
    for (char in normalizeWechatText(value)) {
        append(when (char) {
            '`', '‘', '’', '“', '”', '"', '\'' -> '\''
            '。' -> '.'
            '、' -> ','
            else -> char
        })
    }
}

/** Remove the green blinking insertion caret while preserving the draft's dark text pixels. */
internal fun wechatDraftPixelWithoutCaret(color: Int): Int {
    val red = color shr 16 and 255
    val green = color shr 8 and 255
    val blue = color and 255
    val neutralPaper = minOf(red, green, blue) >= 245 && maxOf(red, green, blue) - minOf(red, green, blue) <= 4
    val greenCaret = green >= 140 && green - maxOf(red, blue) >= 12
    return if (neutralPaper || greenCaret) 0xffffffff.toInt() else color
}

private fun wechatDraftTextByEngine(lines: List<WechatOcrLine>, draft: ReviewRect): Map<String, String> {
    if (!draft.valid) return emptyMap()
    val hints = setOf("", "|", "可按住转文字", "|可按住转文字", "输入消息", "输入文字", "请输入消息", "请输入文字")
    return lines.filter { it.bounds.intersects(draft) }.groupBy { it.engine }
        .filterValues { items -> items.all { draft.contains(it.bounds) } }.mapValues { (_, items) ->
        items
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            .map { normalizeWechatText(it.text) }
            .filterNot { it in hints }
            .joinToString("")
    }
}

private fun wechatSendLabels(lines: List<WechatOcrLine>, app: ReviewRect, draft: ReviewRect) =
    lines.inRegion(app).filter { normalizeWechatText(it.text) == "发送" && !it.bounds.intersects(draft) &&
        it.bounds.left >= app.left + (app.right - app.left) / 2 &&
        it.bounds.top < draft.bottom + (draft.bottom - draft.top) && it.bounds.bottom > draft.top - (draft.bottom - draft.top) }

internal fun wechatSendLabelCount(lines: List<WechatOcrLine>, app: ReviewRect, draft: ReviewRect): Int =
    uniqueBounds(wechatSendLabels(lines, app, draft))

internal fun wechatSendLabelBounds(lines: List<WechatOcrLine>, app: ReviewRect, draft: ReviewRect): ReviewRect? {
    val labels = wechatSendLabels(lines, app, draft)
    return labels.firstOrNull()?.bounds?.takeIf { uniqueBounds(labels) == 1 }
}

internal fun wechatSendPointMatches(lines: List<WechatOcrLine>, app: ReviewRect, draft: ReviewRect,
                                    x: Int, y: Int): Boolean {
    if (x < app.left + (app.right - app.left) / 2 ||
        y < draft.top - (draft.bottom - draft.top) || y >= draft.bottom + (draft.bottom - draft.top)) return false
    val labels = wechatSendLabels(lines, app, draft)
    return uniqueBounds(labels) == 1 && labels.any { it.bounds.contains(ReviewRect(x, y, x + 1, y + 1)) }
}

/** Limit a button retry to the right side near the draft and the requested point. */
internal fun wechatSendCrop(app: ReviewRect, draft: ReviewRect, x: Int, y: Int): ReviewRect? {
    if (!app.contains(draft) || x == Int.MAX_VALUE || y == Int.MAX_VALUE) return null
    val point = ReviewRect(x, y, x + 1, y + 1)
    if (!app.contains(point) || draft.intersects(point)) return null
    val height = draft.bottom.toLong() - draft.top
    val midpoint = app.left.toLong() + (app.right.toLong() - app.left) / 2
    if (x.toLong() < midpoint || y.toLong() < draft.top.toLong() - height ||
        y.toLong() >= draft.bottom.toLong() + height) return null
    val radius = height * 2
    val left = maxOf(midpoint, x.toLong() - radius)
    val top = maxOf(app.top.toLong(), draft.top.toLong() - height, y.toLong() - radius)
    val right = minOf(app.right.toLong(), x.toLong() + radius + 1)
    val bottom = minOf(app.bottom.toLong(), draft.bottom.toLong() + height, y.toLong() + radius + 1)
    return ReviewRect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt()).takeIf { it.contains(point) }
}

/** Compare each OCR engine to itself so duplicate engine results cannot imply a new message. */
internal fun wechatNewMessageObserved(before: List<WechatOcrLine>, after: List<WechatOcrLine>,
                                      app: ReviewRect, regions: SecondaryReviewRegions, text: String): Boolean {
    val expected = normalizeWechatText(text)
    if (expected.isEmpty()) return false
    val old = wechatMessageCounts(before, app, regions, text)
    val new = wechatMessageCounts(after, app, regions, text)
    val afterDraft = joinedByEngine(after.inRegion(regions.draft))
    if (afterDraft.values.any { it.contains(expected) }) return false
    return (old.keys intersect new.keys).any { engine -> new.getValue(engine) > old.getValue(engine) }
}

internal fun wechatMessageCounts(lines: List<WechatOcrLine>, app: ReviewRect,
                                 regions: SecondaryReviewRegions, text: String): Map<String, Int> {
    val expected = normalizeWechatText(text)
    if (expected.isEmpty()) return emptyMap()
    val messageLines = lines.inRegion(app).filter {
        !it.bounds.intersects(regions.title) && !it.bounds.intersects(regions.draft) &&
            it.bounds.left.toLong() + it.bounds.right >= app.left.toLong() + app.right
    }
    return lines.map { it.engine }.toSet().associateWith { engine ->
        uniqueBounds(messageLines.filter { it.engine == engine && normalizeWechatText(it.text) == expected })
    }
}

internal fun wechatMessageBounds(lines: List<WechatOcrLine>, app: ReviewRect,
                                  regions: SecondaryReviewRegions, text: String): List<ReviewRect> {
    val expected = normalizeWechatText(text)
    if (expected.isEmpty()) return emptyList()
    return lines.inRegion(app).filter {
        !it.bounds.intersects(regions.title) && !it.bounds.intersects(regions.draft) &&
            it.bounds.left.toLong() + it.bounds.right >= app.left.toLong() + app.right &&
            normalizeWechatText(it.text) == expected
    }.map { it.bounds }
}

/** Stable, uniquely recognized outgoing chat text above a candidate can detect viewport scroll. */
internal fun wechatStableMessageAnchors(before: List<WechatOcrLine>, after: List<WechatOcrLine>,
                                        app: ReviewRect, regions: SecondaryReviewRegions,
                                        text: String, candidate: ReviewRect): List<ReviewRect> {
    val expected = normalizeWechatText(text)
    fun chatLines(lines: List<WechatOcrLine>) = lines.inRegion(app).filter {
        !it.bounds.intersects(regions.title) && !it.bounds.intersects(regions.draft) &&
            it.bounds.left.toLong() + it.bounds.right >= app.left.toLong() + app.right
    }
    val old = chatLines(before)
    val new = chatLines(after)
    return old.filter { anchor ->
        val value = normalizeWechatText(anchor.text)
        value.length >= 2 && value != expected && value.any { it.isLetter() } &&
            anchor.bounds.bottom <= candidate.top &&
            old.count { it.engine == anchor.engine && normalizeWechatText(it.text) == value } == 1 &&
            new.count { it.engine == anchor.engine && normalizeWechatText(it.text) == value } == 1 &&
            new.any { it.engine == anchor.engine && normalizeWechatText(it.text) == value && it.bounds == anchor.bounds }
    }.map { it.bounds }.distinct()
}
