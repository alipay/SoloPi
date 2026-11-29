package com.alipay.pi.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.alipay.pi.service.accessibility.OcrEngine
import com.alipay.pi.service.accessibility.OcrStatus
import com.alipay.pi.service.accessibility.inspectOcrWindows
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.skill.builtin.sameOcrFrame
import java.text.Normalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Fixed diagnostic codes contain no OCR text, user input, coordinates, or exception details. */
internal enum class VisibleWechatObservationStage {
    QUERY, DISPLAY, SERVICE, APP_WINDOW, PROTECTED_WINDOWS, FIRST_FRAME, FRAME_SIZE,
    FULL_OCR, LIST_MARKERS, LIST_OCCLUDED, ROW_STRUCTURE, ROW_COUNT, CROP_BOUNDS,
    CROP_OCR, CROP_RESOLUTION, SECOND_FRAME, WINDOW_CHANGED, FRAME_CHANGED, TIMEOUT, INTERNAL,
}

internal data class VisibleWechatObservationResult(
    val rows: VisibleWechatRowsResult,
    val failureStage: VisibleWechatObservationStage? = null,
    val cropFailure: VisibleWechatCropFailure? = null,
    val failureRow: Int? = null,
)

/** Read-only candidate observation; no result is a contact binding or a send authorization. */
internal class VisibleWechatObservation(private val ocr: LocalScreenOcr = LocalScreenOcr()) {
    suspend fun observe(control: DisplayControlContext, query: String): VisibleWechatObservationResult {
        val wanted = Normalizer.normalize(query, Normalizer.Form.NFKC).trim()
        if (wanted.isBlank() || wanted.length > 100 || wanted.any(Char::isISOControl)) {
            return failure(VisibleWechatObservationStage.QUERY)
        }
        var stage = VisibleWechatObservationStage.DISPLAY
        var cropFailure: VisibleWechatCropFailure? = null
        var failureRow: Int? = null
        val rows = try {
            withTimeoutOrNull(40_000L) {
                observeOnce(control, wanted, { stage = it }) { row, detail -> failureRow = row; cropFailure = detail }
            }
                ?: return failure(VisibleWechatObservationStage.TIMEOUT)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return failure(stage)
        }
        return if (rows == VisibleWechatRowsResult.Unavailable) failure(stage, cropFailure, failureRow) else VisibleWechatObservationResult(rows)
    }

    private fun failure(stage: VisibleWechatObservationStage, cropFailure: VisibleWechatCropFailure? = null,
                        row: Int? = null): VisibleWechatObservationResult {
        val detail = cropFailure.takeIf { stage == VisibleWechatObservationStage.CROP_RESOLUTION }
        val failureRow = row?.takeIf { detail != null && it in 1..12 }
        Log.i("VisibleWechatObservation", "failure_stage=${stage.name.lowercase()}" +
            (detail?.let { " failure_detail=${it.name.lowercase()}" } ?: "") +
            (failureRow?.let { " failure_row=$it" } ?: ""))
        return VisibleWechatObservationResult(VisibleWechatRowsResult.Unavailable, stage, detail, failureRow)
    }

    private suspend fun observeOnce(control: DisplayControlContext, wanted: String,
                                    mark: (VisibleWechatObservationStage) -> Unit,
                                    cropFailed: (Int, VisibleWechatCropFailure) -> Unit): VisibleWechatRowsResult {
        val displayId = control.activeDisplayId() ?: return VisibleWechatRowsResult.Unavailable
        mark(VisibleWechatObservationStage.SERVICE)
        val service = AccessibilityCoreService.instance ?: return VisibleWechatRowsResult.Unavailable
        mark(VisibleWechatObservationStage.APP_WINDOW)
        val apps = service.windowsOnAllDisplays[displayId].orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val app = apps.singleOrNull() ?: return VisibleWechatRowsResult.Unavailable
        val root = app.root ?: return VisibleWechatRowsResult.Unavailable
        val packageName = try { root.packageName?.toString() } finally { @Suppress("DEPRECATION") root.recycle() }
        if (packageName != "com.tencent.mm") return VisibleWechatRowsResult.Unavailable
        mark(VisibleWechatObservationStage.PROTECTED_WINDOWS)
        val before = inspectOcrWindows(displayId).observation ?: return VisibleWechatRowsResult.Unavailable
        mark(VisibleWechatObservationStage.FIRST_FRAME)
        val requestedAt = SystemClock.uptimeMillis()
        val first = service.takeTimedScreenshot(displayId) ?: return VisibleWechatRowsResult.Unavailable
        try {
            if (!isFreshReviewScreenshot(first.timestampMillis, SystemClock.uptimeMillis(), requestedAt, null)) return VisibleWechatRowsResult.Unavailable
            val bitmap = first.bitmap
            mark(VisibleWechatObservationStage.FRAME_SIZE)
            if (bitmap.width <= 0 || bitmap.height <= 0 || bitmap.width.toLong() * bitmap.height > 16_000_000L) return VisibleWechatRowsResult.Unavailable
            val masked = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return VisibleWechatRowsResult.Unavailable
            val result = try {
                val paint = Paint().apply { color = Color.BLACK }
                val canvas = Canvas(masked)
                before.protectedBounds.forEach { canvas.drawRect(it, paint) }
                mark(VisibleWechatObservationStage.FULL_OCR)
                val full = ocr.recognize(masked)
                if (full.status != OcrStatus.COMPLETE) return VisibleWechatRowsResult.Unavailable
                val lines = full.lines.filter { it.engine == OcrEngine.CHINESE && (it.confidence == null || it.confidence >= 0.4f) }
                    .map { VisibleWechatLine(it.text, ReviewRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom)) }
                mark(VisibleWechatObservationStage.LIST_MARKERS)
                val viewport = visibleWechatListViewport(bitmap.width, bitmap.height, lines) ?: return VisibleWechatRowsResult.Unavailable
                mark(VisibleWechatObservationStage.LIST_OCCLUDED)
                if (before.protectedBounds.any { viewport.intersects(ReviewRect(it.left, it.top, it.right, it.bottom)) }) return VisibleWechatRowsResult.Unavailable
                mark(VisibleWechatObservationStage.ROW_STRUCTURE)
                val all = visibleWechatRows(viewport, lines, true, null) as? VisibleWechatRowsResult.Candidates
                    ?: return VisibleWechatRowsResult.Unavailable
                mark(VisibleWechatObservationStage.ROW_COUNT)
                if (all.rows.size !in 2..12) return VisibleWechatRowsResult.Unavailable
                val resolved = mutableListOf<VisibleWechatRow>()
                for ((index, row) in all.rows.withIndex()) {
                    mark(VisibleWechatObservationStage.CROP_BOUNDS)
                    val padded = paddedVisibleWechatTitleCrop(viewport, row, lines) ?: return VisibleWechatRowsResult.Unavailable
                    val variants = mutableListOf<VisibleWechatTitleCrop>()
                    for (crop in listOf(row.titleBounds, padded).distinct()) {
                        mark(VisibleWechatObservationStage.CROP_BOUNDS)
                        if (!crop.valid || !viewport.contains(crop) || (crop.right - crop.left).toLong() * (crop.bottom - crop.top) > 4_000_000L) {
                            return VisibleWechatRowsResult.Unavailable
                        }
                        val rawCrop = Bitmap.createBitmap(masked, crop.left, crop.top, crop.right - crop.left, crop.bottom - crop.top)
                        val local = try {
                            val enlarged = Bitmap.createScaledBitmap(rawCrop, rawCrop.width * 2, rawCrop.height * 2, true)
                            try {
                                mark(VisibleWechatObservationStage.CROP_OCR)
                                val cropped = ocr.recognize(enlarged)
                                if (cropped.status != OcrStatus.COMPLETE) return VisibleWechatRowsResult.Unavailable
                                cropped.lines.filter { it.engine == OcrEngine.CHINESE && (it.confidence == null || it.confidence >= 0.4f) }.mapNotNull {
                                    val source = WechatOcrLine(it.text, ReviewRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom), it.engine.name)
                                    mapWechatTitleCropLine(source, crop)?.let { mapped -> VisibleWechatLine(mapped.text, mapped.bounds) }
                                }
                            } finally { if (enlarged !== rawCrop) enlarged.recycle() }
                        } finally { rawCrop.recycle() }
                        variants.add(VisibleWechatTitleCrop(crop, local))
                    }
                    mark(VisibleWechatObservationStage.CROP_RESOLUTION)
                    val resolution = diagnoseVisibleWechatTitleVariants(row, variants)
                    val title = resolution.title ?: run {
                        resolution.failure?.let { cropFailed(index + 1, it) }
                        return VisibleWechatRowsResult.Unavailable
                    }
                    resolved.add(row.copy(title = title))
                }
                val matches = resolved.filter { matchesVisibleWechatName(it.title, wanted) }
                if (matches.size > 1) VisibleWechatRowsResult.Ambiguous else VisibleWechatRowsResult.Candidates(matches)
            } finally { masked.recycle() }

            // Verify the entire unprotected frame and window metadata, not just the candidate crop.
            val elapsed = SystemClock.uptimeMillis() - requestedAt
            if (elapsed < 400L) delay(400L - elapsed)
            val secondRequestedAt = SystemClock.uptimeMillis()
            mark(VisibleWechatObservationStage.SECOND_FRAME)
            val second = service.takeTimedScreenshot(displayId) ?: return VisibleWechatRowsResult.Unavailable
            try {
                mark(VisibleWechatObservationStage.WINDOW_CHANGED)
                val after = inspectOcrWindows(displayId).observation ?: return VisibleWechatRowsResult.Unavailable
                if (!isFreshReviewScreenshot(second.timestampMillis, SystemClock.uptimeMillis(), secondRequestedAt, null) ||
                    second.timestampMillis <= first.timestampMillis || before != after ||
                    control.activeDisplayId() != displayId || AccessibilityCoreService.instance !== service) {
                    return VisibleWechatRowsResult.Unavailable
                }
                mark(VisibleWechatObservationStage.FRAME_CHANGED)
                if (!sameOcrFrame(bitmap, second.bitmap, before.protectedBounds, after.protectedBounds)) {
                    return VisibleWechatRowsResult.Unavailable
                }
            } finally { second.bitmap.recycle() }
            return result
        } finally { first.bitmap.recycle() }
    }
}

/** Require the WeChat chat-list title and all four bottom navigation labels. */
internal fun visibleWechatListViewport(width: Int, height: Int, lines: List<VisibleWechatLine>): ReviewRect? {
    if (width !in 1..32_768 || height !in 1..32_768) return null
    val header = lines.filter { it.bounds.top >= 0 && it.bounds.bottom <= height / 6 &&
        (it.bounds.left.toLong() + it.bounds.right) in (width.toLong() * 4 / 5)..(width.toLong() * 6 / 5) &&
        Regex("^微信(?:\\([0-9]+\\))?$").matches(Normalizer.normalize(it.text, Normalizer.Form.NFKC).trim()) }
    if (header.isEmpty()) return null
    val labels = setOf("微信", "通讯录", "发现", "我")
    val footer = lines.filter { it.bounds.top >= height * 4 / 5 && it.bounds.bottom <= height && it.text.trim() in labels }
    if (footer.map { it.text.trim() }.toSet() != labels) return null
    val ordered = footer.groupBy { it.text.trim() }.mapValues { (_, hits) -> hits.map { (it.bounds.left.toLong() + it.bounds.right) / 2 }.distinct() }
    if (ordered.any { it.value.size != 1 } || listOf("微信", "通讯录", "发现", "我").map { ordered.getValue(it).single() }.zipWithNext().any { it.first >= it.second }) return null
    val top = header.maxOf { it.bounds.bottom }
    val bottom = footer.minOf { it.bounds.top }
    return ReviewRect(0, top, width, bottom).takeIf { it.valid }
}
