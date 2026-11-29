package com.alipay.pi.ui.chat

import java.text.Normalizer
import kotlin.math.abs

/** Find the neutral editor surface immediately above the keyboard or the bottom of the app. */
internal fun wechatEditorSurface(
    app: ReviewRect,
    keyboards: List<ReviewRect>,
    pixel: (Int, Int) -> Int,
): ReviewRect? {
    val width = app.right - app.left
    if (!app.valid || width < 300 || keyboards.size > 1) return null
    val keyboard = keyboards.singleOrNull()
    if (keyboard != null && (!keyboard.valid || keyboard.left > app.left ||
            keyboard.right < app.right || keyboard.top <= app.top)) return null
    val bottom = minOf(app.bottom, keyboard?.top ?: app.bottom)
    val step = maxOf(1, width / 360)
    // A gesture navigation inset can leave extra space below the composer when the IME is hidden.
    val allowedGapPercent = if (keyboard == null) 12 else 6
    val scanDepthPercent = allowedGapPercent + 2
    fun x(percent: Int) = app.left + width * percent / 100
    fun neutral(color: Int): Int? {
        val r = color shr 16 and 255
        val g = color shr 8 and 255
        val b = color and 255
        return g.takeIf { maxOf(r, g, b) - minOf(r, g, b) <= 3 }
    }
    val candidates = mutableListOf<ReviewRect>()
    for (offset in 3..scanDepthPercent) {
        val row = bottom - width * offset / 100
        if (row <= app.top) continue
        val background = neutral(pixel(x(1), row)) ?: continue
        val fill = (24..66 step 3).mapNotNull { neutral(pixel(x(it), row)) }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }
            ?.takeIf { it.value >= 8 && abs(it.key - background) >= 5 }?.key ?: continue
        fun isFill(column: Int, y: Int) =
            neutral(pixel(column, y))?.let { abs(it - fill) <= 2 } == true
        val filled = (x(7)..x(87) step step).filter { isFill(it, row) }
        val left = filled.firstOrNull() ?: continue
        val right = filled.last() + step
        if (left !in x(9)..x(20) || right !in x(59)..x(85) ||
            filled.size * step < (right - left) * 4 / 5) continue

        // Text may cover most of a row, but the editor's inner side padding stays visible.
        fun fieldRow(y: Int): Boolean {
            val near = maxOf(step, width / 100)
            val far = maxOf(near + step, width * 17 / 1_000)
            val hasLeftPadding = isFill(left + near, y) || isFill(left + far, y)
            val hasRightPadding = isFill(right - near, y) || isFill(right - far, y)
            return (hasLeftPadding && hasRightPadding) ||
                (1..9).count { isFill(left + (right - left) * it / 10, y) } >= 5
        }

        var top = row
        val limit = maxOf(app.top, bottom - minOf(width * 58 / 100, (app.bottom - app.top) / 4))
        while (top > limit && fieldRow(top - 1)) top--
        var end = row + 1
        while (end < bottom && fieldRow(end)) end++
        if (top == limit || end - top < width * 4 / 100 || bottom - end > width * allowedGapPercent / 100) continue
        val surface = ReviewRect(left - step, top, right + step, end)
        if (app.contains(surface)) candidates += surface
    }
    val largest = candidates.maxByOrNull { (it.right - it.left) * (it.bottom - it.top) } ?: return null
    return largest.takeIf { candidates.count { it.intersects(largest) } == candidates.size && candidates.size >= 2 }
}

internal fun wechatComposerTitle(
    lines: List<WechatOcrLine>,
    app: ReviewRect,
    requested: String,
    allowPartialNickname: Boolean = false,
): Pair<String, ReviewRect>? {
    fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).trim()
    val expected = normalized(requested)
    val band = wechatTitleBand(app)
    val centered = lines.filter { line ->
        band.contains(line.bounds) &&
            line.bounds.left + (line.bounds.right - line.bounds.left) / 2 in
                (app.left + (app.right - app.left) / 3)..(app.right - (app.right - app.left) / 3)
    }
    val exact = centered.filter { matchesVisibleWechatName(normalized(it.text), expected) }
    val candidates = if (exact.isEmpty() && allowPartialNickname) {
        val nickname = matchWechatReplyContact(centered.map { normalized(it.text) }.distinct(), expected) { it }
            ?: return null
        centered.filter { normalized(it.text) == nickname }
    } else exact
    val candidate = candidates.firstOrNull() ?: return null
    if (candidates.any { !it.bounds.intersects(candidate.bounds) || normalized(it.text) != normalized(candidate.text) }) return null
    val margin = (candidate.bounds.bottom - candidate.bounds.top) / 2
    val countBand = ReviewRect(app.left, maxOf(app.top, candidates.minOf { it.bounds.top } - margin),
        app.right, minOf(band.bottom, candidates.maxOf { it.bounds.bottom } + margin))
    val title = if (allowPartialNickname) countBand.copy(
        left = app.left + (app.right - app.left) / 8,
        right = app.right - (app.right - app.left) / 8,
    ) else countBand
    return (candidate.text.trim() to title).takeIf { wechatTitleMatches(lines, title, candidate.text) }
}

internal fun wechatTitleBand(app: ReviewRect): ReviewRect =
    app.copy(bottom = app.top + maxOf((app.bottom - app.top) / 12, (app.right - app.left) / 4))

/** Find a tight OCR crop for the green control within the already checked composer strip. */
internal fun wechatGreenButtonCrop(
    app: ReviewRect,
    strip: ReviewRect,
    pixel: (Int, Int) -> Int,
): ReviewRect? {
    if (!app.contains(strip)) return null
    val width = app.right - app.left
    var left = strip.right
    var right = strip.left
    var top = strip.bottom
    var bottom = strip.top
    var greenPixels = 0
    for (y in strip.top until strip.bottom) {
        for (x in strip.left until strip.right) {
            val color = pixel(x, y)
            val red = color shr 16 and 255
            val green = color shr 8 and 255
            val blue = color and 255
            if (green >= 110 && green - maxOf(red, blue) >= 55) {
                left = minOf(left, x)
                right = maxOf(right, x + 1)
                top = minOf(top, y)
                bottom = maxOf(bottom, y + 1)
                greenPixels++
            }
        }
    }
    val buttonWidth = right - left
    val buttonHeight = bottom - top
    if (buttonWidth !in width * 7 / 100..width * 18 / 100 ||
        buttonHeight !in width * 4 / 100..width * 11 / 100 ||
        buttonWidth <= buttonHeight || greenPixels * 2 < buttonWidth * buttonHeight) return null
    val padding = maxOf(1, width / 150)
    val crop = ReviewRect(left - padding, top - padding, right + padding, bottom + padding)
    return crop.takeIf(strip::contains)
}
