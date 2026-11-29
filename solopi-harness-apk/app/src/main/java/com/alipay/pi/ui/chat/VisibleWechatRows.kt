package com.alipay.pi.ui.chat

import java.text.Normalizer

/** OCR data from one already-protected frame, in original display pixels. */
internal data class VisibleWechatLine(val text: String, val bounds: ReviewRect)

/** An OCR navigation candidate, not a verified contact or permission to send. */
internal data class VisibleWechatRow(
    val title: String,
    val titleBounds: ReviewRect,
    val rowBounds: ReviewRect,
    val previewHash: String? = null,
)

internal sealed class VisibleWechatRowsResult {
    data object Unavailable : VisibleWechatRowsResult()
    data object Ambiguous : VisibleWechatRowsResult()
    data class Candidates(val rows: List<VisibleWechatRow>) : VisibleWechatRowsResult()
}

/**
 * Find visible OCR candidates only. This intentionally refuses layouts without enough
 * evidence for two title/time/summary rows. It cannot prove an off-screen name is unique,
 * determine whether a row is a group, or prove that a later click reaches that row.
 */
internal fun visibleWechatRows(
    viewport: ReviewRect,
    lines: List<VisibleWechatLine>,
    complete: Boolean,
    query: String?,
): VisibleWechatRowsResult {
    val wanted = query?.let(::normalizedVisibleWechatText)
    if (!complete || !viewport.valid || viewport.left < 0 || viewport.top < 0 ||
        viewport.right > 32_768 || viewport.bottom > 32_768 ||
        (wanted != null && (wanted.isBlank() || wanted.length > 100))) {
        return VisibleWechatRowsResult.Unavailable
    }
    val width = viewport.right - viewport.left
    if (width < 100 || viewport.bottom - viewport.top < 100) return VisibleWechatRowsResult.Unavailable
    val visible = lines.filter { it.bounds.intersects(viewport) }
    if (visible.any { !viewport.contains(it.bounds) || !it.bounds.valid || it.text.length > 500 }) return VisibleWechatRowsResult.Unavailable

    data class Header(val title: String, val bounds: ReviewRect)
    val headers = mutableListOf<Header>()
    val timestamps = visible.filter { isVisibleWechatTime(it.text) && it.bounds.left >= viewport.left + width * 3 / 4 }
    for (line in visible) {
        val box = line.bounds
        if (box.left !in (viewport.left + width / 10)..(viewport.left + width * 2 / 5)) continue
        val title = if (box.right >= viewport.left + width * 3 / 4) {
            splitVisibleWechatTitleAndTime(line.text)
        } else {
            val matchingTimes = timestamps.filter { verticalOverlap(box, it.bounds) }
            if (matchingTimes.isEmpty()) null else normalizedVisibleWechatText(line.text)
        } ?: continue
        if (title.isBlank() || title.length > 100 || isVisibleWechatTime(title)) continue
        if (title.any(Char::isISOControl)) return VisibleWechatRowsResult.Unavailable
        headers.add(Header(title, box))
    }
    // Two engines may detect the same title; conflicting overlapping detections are unsafe.
    val distinct = mutableListOf<Header>()
    for (header in headers.sortedBy { it.bounds.top }) {
        val existing = distinct.firstOrNull { it.bounds.intersects(header.bounds) }
        if (existing == null) distinct.add(header)
        else if (existing.title != header.title) return VisibleWechatRowsResult.Unavailable
    }
    if (distinct.size < 2) return VisibleWechatRowsResult.Unavailable
    data class StructuredRow(val header: Header, val summaryBottom: Int)
    val structured = mutableListOf<StructuredRow>()
    for (i in distinct.indices) {
        val header = distinct[i]
        val nextTop = distinct.getOrNull(i + 1)?.bounds?.top ?: viewport.bottom
        if (nextTop <= header.bounds.bottom) return VisibleWechatRowsResult.Unavailable
        // Require a separate summary below the title, before the next title, in the text column.
        val summaries = visible.filter { line ->
            line.bounds.top >= header.bounds.bottom && line.bounds.bottom <= nextTop &&
                line.bounds.left in (header.bounds.left - width / 10)..(header.bounds.left + width / 10) &&
                !isVisibleWechatTime(line.text) && normalizedVisibleWechatText(line.text).isNotBlank()
        }
        if (summaries.isEmpty()) return VisibleWechatRowsResult.Unavailable
        structured.add(StructuredRow(header, summaries.maxOf { it.bounds.bottom }))
    }
    val rows = mutableListOf<VisibleWechatRow>()
    for (i in structured.indices) {
        val current = structured[i]
        val header = current.header
        // Inferred boundaries stay in the empty gaps between an observed summary and
        // the next title. They are navigation hints, not application-provided row IDs.
        val top = structured.getOrNull(i - 1)?.let { (it.summaryBottom + header.bounds.top) / 2 } ?: viewport.top
        val bottom = structured.getOrNull(i + 1)?.let { (current.summaryBottom + it.header.bounds.top) / 2 } ?: viewport.bottom
        if (top > header.bounds.top || bottom < header.bounds.bottom || top >= bottom) return VisibleWechatRowsResult.Unavailable
        val row = VisibleWechatRow(header.title, header.bounds, ReviewRect(viewport.left, top, viewport.right, bottom))
        if (wanted == null || matchesVisibleWechatName(header.title, wanted)) rows.add(row)
    }
    return when {
        wanted != null && rows.size > 1 -> VisibleWechatRowsResult.Ambiguous
        else -> VisibleWechatRowsResult.Candidates(rows)
    }
}

/**
 * Add small whitespace inside the inferred row while rejecting any observed foreign
 * text, timestamp, or neighbouring line. A title/time merged OCR box has no reliable
 * time boundary and is deliberately rejected rather than clipped heuristically.
 */
internal fun paddedVisibleWechatTitleCrop(viewport: ReviewRect, row: VisibleWechatRow,
                                         lines: List<VisibleWechatLine>): ReviewRect? {
    if (viewport.left < 0 || viewport.top < 0 || viewport.right > 32_768 || viewport.bottom > 32_768 ||
        !viewport.contains(row.rowBounds) || !row.rowBounds.contains(row.titleBounds)) return null
    val width = viewport.right - viewport.left
    if (width < 100 || row.titleBounds.right >= viewport.left + width * 3 / 4) return null
    val title = row.titleBounds
    val crop = ReviewRect(
        maxOf(row.rowBounds.left, viewport.left + width / 10, title.left - 8),
        maxOf(row.rowBounds.top, title.top - 8),
        minOf(row.rowBounds.right, viewport.left + width * 3 / 4, title.right + 8),
        minOf(row.rowBounds.bottom, title.bottom + 8),
    )
    if (!crop.contains(title) || !row.rowBounds.contains(crop)) return null
    if (lines.any { line -> line.bounds.intersects(crop) &&
            !(line.bounds.intersects(title) && normalizedVisibleWechatText(line.text) == row.title) }) return null
    return crop
}

private fun normalizedVisibleWechatText(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).trim()

private val visibleWechatTime = Regex(
    "(?:(?:(?:凌晨|早上|上午|中午|下午|晚上)\\s*)?[0-9]{1,2}:[0-9]{2}|昨天|前天|" +
        "星期[一二三四五六日天]|周[一二三四五六日天]|[0-9]{1,2}/[0-9]{1,2}|" +
        "(?:[0-9]{4}年\\s*)?[0-9]{1,2}月\\s*[0-9]{1,2}日)"
)
private fun isVisibleWechatTime(value: String) = visibleWechatTime.matches(normalizedVisibleWechatText(value))
private fun splitVisibleWechatTitleAndTime(value: String): String? {
    val text = normalizedVisibleWechatText(value)
    val match = Regex("^(.+?)\\s+(${visibleWechatTime.pattern})$").matchEntire(text) ?: return null
    return match.groupValues[1].trim().takeIf { it.isNotBlank() }
}
private fun verticalOverlap(a: ReviewRect, b: ReviewRect) = a.top < b.bottom && b.top < a.bottom
internal fun matchesVisibleWechatName(title: String, wanted: String): Boolean {
    if (title == wanted) return true
    val match = Regex("^.+\\(([^()]+)\\)$").matchEntire(title) ?: return false
    return match.groupValues[1] == wanted
}

internal enum class VisibleWechatCropFailure {
    CROP_OUTSIDE_TITLE, EMPTY, OUTSIDE_BOUNDS, MULTIPLE_VALUES, TOO_SHORT,
    LENGTH_MISMATCH, MULTIPLE_CHARACTER_DIFF, BRACKET_MISMATCH, VARIANT_CONFLICT,
}

internal data class VisibleWechatTitleResolution(val title: String?, val failure: VisibleWechatCropFailure?)
internal data class VisibleWechatTitleCrop(val bounds: ReviewRect, val lines: List<VisibleWechatLine>)

/** The crop is from the same frame and restricted to one title; conflicts fail closed. */
internal fun diagnoseVisibleWechatTitle(row: VisibleWechatRow, titleCrop: ReviewRect,
                                       cropped: List<VisibleWechatLine>): VisibleWechatTitleResolution {
    fun rejected(reason: VisibleWechatCropFailure) = VisibleWechatTitleResolution(null, reason)
    if (!row.rowBounds.contains(titleCrop) || !titleCrop.contains(row.titleBounds) ||
        titleCrop.left < row.titleBounds.left - 8 || titleCrop.top < row.titleBounds.top - 8 ||
        titleCrop.right > row.titleBounds.right + 8 || titleCrop.bottom > row.titleBounds.bottom + 8) {
        return rejected(VisibleWechatCropFailure.CROP_OUTSIDE_TITLE)
    }
    if (cropped.isEmpty()) return rejected(VisibleWechatCropFailure.EMPTY)
    if (cropped.any { !titleCrop.contains(it.bounds) }) return rejected(VisibleWechatCropFailure.OUTSIDE_BOUNDS)
    val values = cropped.map { normalizedVisibleWechatText(it.text) }.filter { it.isNotBlank() }.distinct()
    if (values.isEmpty()) return rejected(VisibleWechatCropFailure.EMPTY)
    if (values.size != 1) return rejected(VisibleWechatCropFailure.MULTIPLE_VALUES)
    val original = normalizedVisibleWechatText(row.title)
    val candidate = values.single()
    if (candidate == original) return VisibleWechatTitleResolution(original, null)
    val a = original.codePoints().toArray()
    val b = candidate.codePoints().toArray()
    if (a.size < 4) return rejected(VisibleWechatCropFailure.TOO_SHORT)
    if (a.size != b.size) return rejected(VisibleWechatCropFailure.LENGTH_MISMATCH)
    if (a.indices.count { a[it] != b[it] } != 1) return rejected(VisibleWechatCropFailure.MULTIPLE_CHARACTER_DIFF)
    if (original.count { it == '(' } != candidate.count { it == '(' } ||
        original.count { it == ')' } != candidate.count { it == ')' }) return rejected(VisibleWechatCropFailure.BRACKET_MISMATCH)
    return VisibleWechatTitleResolution(candidate, null)
}

internal fun resolveVisibleWechatTitle(row: VisibleWechatRow, titleCrop: ReviewRect,
                                      cropped: List<VisibleWechatLine>): String? =
    diagnoseVisibleWechatTitle(row, titleCrop, cropped).title

/** Accept one or more independently valid readings only if all valid readings agree. */
internal fun diagnoseVisibleWechatTitleVariants(row: VisibleWechatRow,
                                               variants: List<VisibleWechatTitleCrop>): VisibleWechatTitleResolution {
    if (variants.isEmpty()) return VisibleWechatTitleResolution(null, VisibleWechatCropFailure.EMPTY)
    val resolved = variants.map { diagnoseVisibleWechatTitle(row, it.bounds, it.lines) }
    val accepted = resolved.mapNotNull { it.title }.distinct()
    return when (accepted.size) {
        0 -> resolved.last()
        1 -> VisibleWechatTitleResolution(accepted.single(), null)
        else -> VisibleWechatTitleResolution(null, VisibleWechatCropFailure.VARIANT_CONFLICT)
    }
}
