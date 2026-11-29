package com.alipay.pi.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.AccessibilityUiEventClock
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.alipay.pi.service.accessibility.OcrStatus
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.wechat.ObservedWechatContact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

internal enum class SecondaryReviewResult { CONFIRMED, DECLINED, UNAVAILABLE, CHANGED }

private data class ReviewFrame(val inspection: SecondaryReviewInspection, val png: ByteArray, val hash: ByteArray)
private sealed interface ReviewCapture {
    data class Success(val frame: ReviewFrame) : ReviewCapture
    data object BoundsUnavailable : ReviewCapture
    data object Unavailable : ReviewCapture
}

private sealed interface ContactProfileRead {
    data class Verified(val contact: ObservedWechatContact) : ContactProfileRead
    data object Unstable : ContactProfileRead
    data object Rejected : ContactProfileRead
}

internal data class WechatComposer(
    val contact: String,
    val regions: SecondaryReviewRegions,
    val x: Int,
    val y: Int,
)

internal data class SecondaryWechatVisualProof<T>(
    val value: T,
    val inspection: SecondaryReviewInspection,
    val eventSequence: Long,
)

/** The OCR baseline is kept in memory for this one active send only. */
internal class SecondaryWechatOcrReview(private val ocr: LocalScreenOcr = LocalScreenOcr()) {
    private data class IncomingAnchor(
        val windowId: Int,
        val app: ReviewRect,
        val line: WechatOcrLine,
        val bands: List<IncomingBand>,
    )

    private data class IncomingBand(
        val band: ReviewRect,
        val hasConversationBottom: Boolean,
        val hasContentEnd: Boolean,
        val pixels: ByteArray,
    )

    private var incomingAnchor: IncomingAnchor? = null
    private var beforeSend: List<WechatOcrLine>? = null
    private var beforeSendImage: ByteArray? = null
    private var beforeSendRegions: SecondaryReviewRegions? = null
    var failureReason: String = "screen_unavailable"
        private set

    fun clear() { incomingAnchor = null; beforeSend = null; beforeSendImage = null; beforeSendRegions = null }

    suspend fun confirmAutomaticReply(
        control: DisplayControlContext, display: Int, windowId: Int, contact: String, incoming: String, reply: String,
        attempts: Int,
    ): Boolean {
        val baseline = beforeSend ?: return false
        val baselineRegions = beforeSendRegions ?: return false
        repeat(attempts) { attempt ->
            if (attempt > 0) delay(700)
            val composer = locateComposer(windowId, contact, locateSend = false, allowPartialNickname = true)
                ?: return@repeat
            val result = verifyReplyFrame(control, display, composer.regions, composer.contact,
                normalizeCaretIn = composer.regions.draft, ignoreChatScrollbar = true) { frame, lines ->
                if (frame.inspection.app.id != windowId ||
                    !wechatTitleMatches(lines, composer.regions.title, composer.contact)) {
                    Log.i("SecondaryWechatReply", "confirmation_check=chat")
                    return@verifyReplyFrame null
                }
                val app = frame.inspection.app.bounds
                val bitmap = android.graphics.BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size)
                    ?: return@verifyReplyFrame null
                try {
                    var failure = ""
                    fun confirmed(evidence: List<WechatOcrLine>): Boolean =
                        wechatReplyAppearedAfterIncoming(baseline, evidence, app, baselineRegions, composer.regions,
                            incoming, reply, sharesOutgoingBubble = { first, next ->
                                wechatLinesShareOutgoingBubble(first, next, app, bitmap::getPixel)
                            }, hasOutgoingBubbleFill = { line ->
                                wechatOutgoingBubbleFill(line, app, bitmap::getPixel)
                            }, unavailable = { failure = it })
                    if (confirmed(lines)) return@verifyReplyFrame Unit
                    if (failure == "incoming" || failure == "outgoing_reply") {
                        val (region, recent) = recognizeRecentChat(frame, composer.regions)
                            ?: return@verifyReplyFrame null
                        if (confirmed(lines.filterNot { region.contains(it.bounds) } + recent)) return@verifyReplyFrame Unit
                    }
                    Log.i("SecondaryWechatReply", "confirmation_check=$failure")
                    null
                } finally {
                    bitmap.recycle()
                }
            }
            if (result != null) return true
        }
        return false
    }

    suspend fun readReplyPreview(
        control: DisplayControlContext, display: Int, contact: String, textHash: String?,
    ): SecondaryWechatVisualProof<VisibleWechatRow>? =
        verifyReplyFrame(control, display, null) { frame, lines ->
            if (frame.inspection.imeBounds.isNotEmpty()) null
            else wechatReplyPreviewRow(lines, frame.inspection.app.bounds, contact, textHash,
                recognizeMarkerCrop = { region -> recognizeCrop(frame.png, region, scale = 3) },
                recognizeSummaryCrop = { region -> recognizeCrop(frame.png, region, scale = 3) },
                allowNicknameNavigation = true) {
                Log.i("SecondaryWechatReply", "preview_check=$it")
            }
        }

    suspend fun readReplyIncoming(
        control: DisplayControlContext, display: Int, window: Int, composer: WechatComposer, textHash: String,
        recordBeforeSend: Boolean = false, keepAnchor: Boolean = false,
        requireUnanswered: Boolean = false, attempts: Int = 3,
    ): SecondaryWechatVisualProof<String>? {
        if (keepAnchor) incomingAnchor = null
        repeat(attempts) { attempt ->
            if (attempt > 0) delay(450)
            if (control.activeDisplayId() != display) return null
            val proof = verifyReplyFrame(control, display, composer.regions, composer.contact,
                normalizeCaretIn = composer.regions.draft.takeIf { recordBeforeSend }) { frame, lines ->
                if (frame.inspection.app.id != window || !wechatTitleMatches(lines, composer.regions.title, composer.contact)) {
                    Log.i("SecondaryWechatReply", "incoming_check=title")
                    return@verifyReplyFrame null
                }
                val app = frame.inspection.app.bounds
                if (recordBeforeSend) {
                    val checkedDraft = beforeSendImage ?: return@verifyReplyFrame null
                    val toolbar = app.copy(top = composer.regions.draft.top)
                    val protected = listOf(composer.regions.title, toolbar)
                    val first = reviewRegionsHash(checkedDraft, protected, normalizeCaretIn = composer.regions.draft)
                    if (beforeSendRegions != composer.regions || first == null ||
                        reviewRegionsHash(frame.png, protected, normalizeCaretIn = composer.regions.draft)
                            ?.contentEquals(first) != true) {
                        Log.i("SecondaryWechatReply", "incoming_check=draft_or_send_changed")
                        return@verifyReplyFrame null
                    }
                }
                val (conversationBottom, contentEnd) = run {
                    val image = android.graphics.BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size)
                    try {
                        image?.let {
                            val separator = wechatConversationBottom(app, composer.regions.draft, it::getPixel)
                            val end = if (keepAnchor || recordBeforeSend) {
                                separator?.let { edge -> wechatConversationContentEnd(app, edge, image::getPixel) }
                            } else null
                            separator to end
                        } ?: (null to null)
                    } finally { image?.recycle() }
                }
                var failure = ""
                suspend fun latest(evidence: List<WechatOcrLine>): Triple<String, List<WechatOcrLine>, IncomingAnchor?>? {
                    val line = wechatLatestIncomingLine(evidence, app, composer.regions, textHash) { failure = it }
                        ?: return null
                    if (requireUnanswered) {
                        if (!recordBeforeSend && !replyEditorEmpty(frame, evidence, composer.regions.draft)) {
                            failure = "backlog_editor_ambiguous"
                            return null
                        }
                        val image = android.graphics.BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size) ?: return null
                        val isTail = try {
                            wechatBacklogAtVisibleTail(app, composer.regions.draft, line.bounds, image::getPixel)
                        } finally { image.recycle() }
                        if (!isTail) {
                            failure = "backlog_tail_unverified"
                            return null
                        }
                    }
                    val anchor = if (keepAnchor) {
                        val edges = buildList {
                            if (contentEnd != null) add(conversationBottom to contentEnd)
                            if (conversationBottom != null) add(conversationBottom to null)
                            add(null to null)
                        }
                        val bands = edges.mapNotNull { (separator, end) ->
                            wechatIncomingBand(app, composer.regions, line.bounds, separator, end)?.let { band ->
                                reviewRegionsHash(frame.png, listOf(band))?.let {
                                    IncomingBand(band, separator != null, end != null, it)
                                }
                            }
                        }
                        IncomingAnchor(window, app, line, bands)
                    } else null
                    return Triple(line.text.trim(), evidence, anchor)
                }
                latest(lines)?.let { return@verifyReplyFrame it }
                if (failure == "message_text" && conversationBottom != null) {
                    val crop = wechatRecentIncomingCrop(app, composer.regions, conversationBottom)
                    if (crop != null) {
                        val reread = recognizeCrop(frame.png, crop, scale = 3).orEmpty()
                        latest(lines + reread)?.let {
                            Log.i("SecondaryWechatReply", "incoming_check=tail_crop")
                            return@verifyReplyFrame it
                        }
                    }
                }
                if (recordBeforeSend && failure == "message_text") {
                    val anchor = incomingAnchor?.takeIf { it.windowId == window && it.app == app }
                    val bands = anchor?.bands.orEmpty().filter {
                        (!it.hasConversationBottom || conversationBottom != null) && (!it.hasContentEnd || contentEnd != null)
                    }
                    for (baseline in bands) {
                        val separator = conversationBottom.takeIf { baseline.hasConversationBottom }
                        val end = contentEnd.takeIf { baseline.hasContentEnd }
                        val shift = (end ?: separator ?: composer.regions.draft.top) - baseline.band.bottom
                        checkNotNull(anchor)
                        val box = anchor.line.bounds.let { it.copy(top = it.top + shift, bottom = it.bottom + shift) }
                        val band = wechatIncomingBand(app, composer.regions, box, separator, end)
                        if (band != null) {
                            val padding = (app.right - app.left) / 22
                            val crop = ReviewRect(box.left - padding, maxOf(composer.regions.title.bottom, box.top - padding),
                                box.right + padding, minOf(band.bottom, box.bottom + padding))
                            if (app.contains(crop)) {
                                latest(lines + recognizeCrop(frame.png, crop, scale = 2).orEmpty())
                                    ?.let { return@verifyReplyFrame it }
                            }
                            // Require the entire chat band to match so new content cannot hide below the anchor.
                            val pixelsMatch = reviewRegionsHash(frame.png, listOf(band))?.contentEquals(baseline.pixels) == true
                            if (pixelsMatch) {
                                latest(lines + anchor.line.copy(bounds = box))?.let {
                                    Log.i("SecondaryWechatReply", "incoming_check=stable_chat_band")
                                    return@verifyReplyFrame it
                                }
                            }
                            Log.i("SecondaryWechatReply", "anchor_check=${if (pixelsMatch) failure else "pixels_changed"}")
                        } else {
                            Log.i("SecondaryWechatReply", "anchor_check=band_unavailable")
                        }
                    }
                    if (bands.isEmpty()) {
                        Log.i("SecondaryWechatReply", "anchor_check=anchor_unavailable")
                    }
                }
                if (failure == "message_text") {
                    val recent = recognizeRecentChat(frame, composer.regions)
                    if (recent != null) {
                        val combined = lines + recent.second
                        latest(combined)?.let { return@verifyReplyFrame it }
                    }
                    if (failure == "message_text") {
                        val width = app.right - app.left
                        val incomingColumn = ReviewRect(app.left + width / 12,
                            maxOf(composer.regions.title.bottom, composer.regions.draft.top - width),
                            app.left + width * 4 / 5, composer.regions.draft.top)
                        if (app.contains(incomingColumn)) {
                            val columnLines = recognizeCrop(frame.png, incomingColumn, scale = 3).orEmpty()
                            val combined = lines + columnLines
                            latest(combined)?.let { return@verifyReplyFrame it }
                        }
                    }
                }
                Log.i("SecondaryWechatReply", "incoming_check=$failure")
                null
            } ?: return@repeat
            val (message, lines, anchor) = proof.value
            if (keepAnchor) incomingAnchor = anchor
            if (recordBeforeSend) {
                beforeSend = lines
                beforeSendRegions = composer.regions
            }
            return SecondaryWechatVisualProof(message, proof.inspection, proof.eventSequence)
        }
        return null
    }

    private suspend fun recognizeRecentChat(
        frame: ReviewFrame, regions: SecondaryReviewRegions,
    ): Pair<ReviewRect, List<WechatOcrLine>>? {
        val app = frame.inspection.app.bounds
        val width = app.right - app.left
        val recent = app.copy(top = maxOf(regions.title.bottom, regions.draft.top - width * 5 / 4),
            bottom = regions.draft.top)
        if (!app.contains(recent)) return null
        val enlarged = recognizeCrop(frame.png, recent) ?: return null
        return recent to enlarged
    }

    suspend fun locateReplyProfile(
        control: DisplayControlContext, display: Int, expectedWindow: Int, verifiedDetailsContact: String,
    ): SecondaryWechatVisualProof<Pair<Int, Int>>? {
        repeat(3) { attempt ->
            if (attempt > 0) delay(500)
            if (control.activeDisplayId() != display) return null
            val frame = captureReviewFrame(control, display, null, allowEmptyWechat = true) ?: return@repeat
            if (frame.inspection.app.id != expectedWindow || frame.inspection.imeBounds.isNotEmpty()) return null
            val app = frame.inspection.app.bounds
            val lines = recognize(frame.png) ?: return@repeat
            var failure = ""
            fun targetFrom(evidence: List<WechatOcrLine>) =
                wechatPrivateProfilePoint(evidence, app, verifiedDetailsContact) { failure = it }
            val target = targetFrom(lines) ?: if (failure == "contact_label") {
                val crop = wechatPrivateDetailsContactRegion(app)
                val localized = recognizeCrop(frame.png, crop, scale = 3).orEmpty()
                targetFrom(lines.filterNot { crop.contains(it.bounds) } + localized.filter { crop.contains(it.bounds) })
            } else null
            if (target == null) {
                Log.i("SecondaryWechatReply", "profile_target_check=$failure")
                return@repeat
            }
            if (inspectSecondaryReviewWindows(display, null, allowEmptyWechat = true) == frame.inspection) {
                return SecondaryWechatVisualProof(target, frame.inspection, AccessibilityUiEventClock.snapshot().sequence)
            }
        }
        return null
    }

    private suspend fun <T : Any> verifyReplyFrame(
        control: DisplayControlContext, display: Int, regions: SecondaryReviewRegions?,
        expectedTitle: String? = null,
        normalizeCaretIn: ReviewRect? = null,
        ignoreChatScrollbar: Boolean = false,
        observe: suspend (ReviewFrame, List<WechatOcrLine>) -> T?,
    ): SecondaryWechatVisualProof<T>? {
        val first = captureReviewFrame(control, display, regions, allowEmptyWechat = true) ?: return null
        if (first.inspection.app.packageName != "com.tencent.mm") return null
        val recognized = recognize(first.png) ?: return null
        val lines = if (regions != null && expectedTitle != null) {
            val title = regions.title
            if (wechatTitleMatches(recognized, title, expectedTitle)) recognized
            else recognized + recognizeCrop(first.png, title).orEmpty() +
                recognizeTitleCenter(first.png, wechatTitleBand(first.inspection.app.bounds)).filter { title.contains(it.bounds) }
        } else recognized
        val value = observe(first, lines) ?: return null
        val second = captureReviewFrame(control, display, regions, allowEmptyWechat = true) ?: return null
        val sequence = AccessibilityUiEventClock.snapshot()
        val app = first.inspection.app.bounds
        val width = app.right - app.left
        // Status icons change independently of WeChat. Compare the page and composer below that strip.
        val page = app.copy(top = app.top + width * 12 / 100)
        val content = if (ignoreChatScrollbar && regions != null && regions.draft.top in (page.top + 1) until page.bottom) {
            // The scroll thumb can fade after sending while the messages and toolbar stay put.
            listOf(page.copy(right = page.right - width / 60, bottom = regions.draft.top),
                page.copy(top = regions.draft.top))
        } else listOf(page)
        val stablePixels = first.hash.contentEquals(second.hash) ||
            reviewRegionsHash(first.png, content, normalizeCaretIn = normalizeCaretIn)?.let { original ->
                reviewRegionsHash(second.png, content, normalizeCaretIn = normalizeCaretIn)?.contentEquals(original)
            } == true
        if (first.inspection != second.inspection || !stablePixels) {
            Log.i("SecondaryWechatReply", "read_check=frame_changed")
            return null
        }
        val current = AccessibilityUiEventClock.snapshot()
        val failure = when {
            !sequence.available || !current.available -> "event_source_unavailable"
            current.sequence != sequence.sequence -> "event_sequence_changed"
            inspectSecondaryReviewWindows(display, regions, allowEmptyWechat = true) != second.inspection -> "window_changed"
            else -> null
        }
        if (failure != null) {
            Log.i("SecondaryWechatReply", "read_check=$failure")
            return null
        }
        return SecondaryWechatVisualProof(value, second.inspection, sequence.sequence)
    }

    suspend fun readContactProfile(control: DisplayControlContext, display: Int, expected: String,
                                   fromPrivateChat: Boolean): ObservedWechatContact? {
        repeat(3) { attempt ->
            if (attempt > 0) delay(700)
            if (control.activeDisplayId() != display) return null
            when (val result = readContactProfileOnce(control, display, expected, fromPrivateChat)) {
                is ContactProfileRead.Verified -> return result.contact
                ContactProfileRead.Rejected -> return null
                ContactProfileRead.Unstable -> Unit
            }
        }
        return null
    }

    private suspend fun readContactProfileOnce(control: DisplayControlContext, display: Int, expected: String,
                                               fromPrivateChat: Boolean): ContactProfileRead {
        fun unavailable(stage: String, retryable: Boolean = false): ContactProfileRead {
            Log.i("SecondaryWechatBinding", "stage=$stage")
            return if (retryable) ContactProfileRead.Unstable else ContactProfileRead.Rejected
        }
        val first = captureReviewFrame(control, display, null, allowEmptyWechat = true)
            ?: return unavailable("first_frame", retryable = true)
        if (first.inspection.app.packageName != "com.tencent.mm" || first.inspection.imeBounds.isNotEmpty()) {
            return unavailable("not_profile_window")
        }
        val app = first.inspection.app.bounds
        val regions = wechatContactProfileRegions(app)
        val initial = recognizeContactProfile(first, regions, expected, fromPrivateChat) ?: return unavailable("first_identity")
        val second = captureReviewFrame(control, display, null, allowEmptyWechat = true)
            ?: return unavailable("second_frame", retryable = true)
        if (second.inspection != first.inspection) return unavailable("window_changed", retryable = true)
        val confirmed = recognizeContactProfile(second, regions, expected, fromPrivateChat)
        if (confirmed != initial) return unavailable("identity_changed")
        val firstHash = reviewRegionsHash(first.png, regions) ?: return unavailable("first_pixels")
        val secondHash = reviewRegionsHash(second.png, regions) ?: return unavailable("second_pixels")
        if (!secondHash.contentEquals(firstHash)) return unavailable("pixels_changed", retryable = true)
        if (control.activeDisplayId() != display ||
            inspectSecondaryReviewWindows(display, null, allowEmptyWechat = true) != second.inspection) {
            return unavailable("window_changed_after_ocr", retryable = true)
        }
        return ContactProfileRead.Verified(initial)
    }

    private suspend fun recognizeContactProfile(
        frame: ReviewFrame,
        profile: List<ReviewRect>,
        expected: String,
        fromPrivateChat: Boolean,
    ): ObservedWechatContact? {
        var failure: WechatProfileReadFailure? = null
        val app = frame.inspection.app.bounds
        val (header, actions) = profile
        val zoomedHeader = recognizeCrop(frame.png, header)
        val zoomedActions = if (fromPrivateChat) emptyList() else recognizeCrop(frame.png, actions)
        if (zoomedHeader != null && zoomedActions != null) {
            wechatContactFromProfile(zoomedHeader + zoomedActions, app, expected, fromPrivateChat) { failure = it }
                ?.let { return it }
            Log.i("SecondaryWechatBinding", "profile_crops_result=${failure?.name}")
            if (failure == WechatProfileReadFailure.CONFLICT) return null
        }
        val lines = recognize(frame.png) ?: return null
        wechatContactFromProfile(lines, app, expected, fromPrivateChat) { failure = it }?.let { return it }
        // Log only whether the expected kinds of evidence are present, never their recognized text.
        Log.i("SecondaryWechatBinding", "full_frame_result=${failure?.name} " +
            "nonempty=${lines.isNotEmpty()} name_seen=${lines.any { wechatProfileNameMatches(it.text, expected) }} " +
            "id_label_seen=${lines.any { normalizeWechatText(it.text).contains("微信号") }}")
        return null
    }

    suspend fun locateComposer(expectedWindowId: Int, contact: String, locateSend: Boolean,
                               allowPartialNickname: Boolean = false): WechatComposer? {
        locateComposerOnce(expectedWindowId, contact, locateSend, allowPartialNickname)?.let { return it }
        // The keyboard can change the window list between capture and inspection.
        // Retry observation once without dispatching any action.
        delay(700)
        return locateComposerOnce(expectedWindowId, contact, locateSend, allowPartialNickname)
    }

    private suspend fun locateComposerOnce(expectedWindowId: Int, contact: String, locateSend: Boolean,
                                           allowPartialNickname: Boolean): WechatComposer? {
        fun failed(reason: WechatReviewDiagnostic): WechatComposer? {
            failureReason = reason.code
            Log.i("SecondaryReview", "stage=LOCATE_COMPOSER locate_send=$locateSend result=${reason.code}")
            return null
        }
        val control = coroutineContext[DisplayControlContext] ?: return failed(WechatReviewDiagnostic.SCREEN_UNAVAILABLE)
        val display = control.activeDisplayId() ?: return failed(WechatReviewDiagnostic.SCREEN_UNAVAILABLE)
        val frame = captureReviewFrame(control, display, null, allowEmptyWechat = true)
            ?: return failed(WechatReviewDiagnostic.FIRST_CAPTURE_UNAVAILABLE)
        val inspection = frame.inspection
        if (inspection.app.id != expectedWindowId || inspection.app.packageName != "com.tencent.mm") {
            return failed(WechatReviewDiagnostic.WINDOW_CHANGED)
        }
        val app = inspection.app.bounds
        val draft = editorSurface(frame) ?: return failed(WechatReviewDiagnostic.REGIONS_UNAVAILABLE)
        val lines = recognize(frame.png) ?: return failed(WechatReviewDiagnostic.FIRST_OCR_UNAVAILABLE)
        val titleBand = wechatTitleBand(app)
        val (resolved, title) = wechatComposerTitle(lines, app, contact, allowPartialNickname) ?: run {
            val withTitleBand = lines + recognizeCrop(frame.png, titleBand).orEmpty()
            wechatComposerTitle(withTitleBand, app, contact, allowPartialNickname)
                ?: wechatComposerTitle(withTitleBand + recognizeTitleCenter(frame.png, titleBand), app, contact, allowPartialNickname)
        } ?: return failed(WechatReviewDiagnostic.TITLE_UNRECOGNIZED)
        val regions = SecondaryReviewRegions(title, draft)
        if (!wechatRegionsPlausible(app, regions)) return failed(WechatReviewDiagnostic.REGIONS_UNAVAILABLE)
        val point = if (locateSend) {
            val labels = wechatSendLabelCount(lines, app, draft)
            if (labels > 1) return failed(WechatReviewDiagnostic.SEND_BUTTON_UNRECOGNIZED)
            val sendLines = if (labels == 1) lines else recognizeComposerSendStrip(frame, draft)
                ?: return failed(WechatReviewDiagnostic.SEND_BUTTON_UNRECOGNIZED)
            wechatSendLabelBounds(sendLines, app, draft) ?: return failed(WechatReviewDiagnostic.SEND_BUTTON_UNRECOGNIZED)
        } else draft
        val verified = inspectSecondaryReviewWindows(display, regions, allowEmptyWechat = true)
        if (verified != inspection || control.activeDisplayId() != display) return failed(WechatReviewDiagnostic.WINDOW_CHANGED)
        failureReason = WechatReviewDiagnostic.CONFIRMED.code
        return WechatComposer(resolved, regions, point.left + (point.right - point.left) / 2,
            point.top + (point.bottom - point.top) / 2)
    }

    private fun editorSurface(frame: ReviewFrame): ReviewRect? {
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size) ?: return null
        return try {
            wechatEditorSurface(frame.inspection.app.bounds, frame.inspection.imeBounds, bitmap::getPixel)
        } finally { bitmap.recycle() }
    }

    private fun composerSendStrip(frame: ReviewFrame, draft: ReviewRect): ReviewRect? {
        val app = frame.inspection.app.bounds
        return ReviewRect(draft.right, draft.top, app.right,
            minOf(app.bottom, frame.inspection.imeBounds.singleOrNull()?.top ?: app.bottom))
            .takeIf(app::contains)
    }

    private suspend fun recognizeComposerSendStrip(frame: ReviewFrame, draft: ReviewRect): List<WechatOcrLine>? {
        val app = frame.inspection.app.bounds
        val strip = composerSendStrip(frame, draft) ?: return null
        val lines = recognizeCrop(frame.png, strip)
        if (lines != null && wechatSendLabelCount(lines, app, draft) != 0) return lines
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size) ?: return null
        val button = try {
            wechatGreenButtonCrop(app, strip, bitmap::getPixel)
        } finally { bitmap.recycle() }
        // Color only narrows the sample. OCR still has to find the exact label.
        return button?.let { recognizeCrop(frame.png, it, normalizeGreenButton = true) }
    }

    private suspend fun replyEditorEmpty(frame: ReviewFrame, lines: List<WechatOcrLine>, draft: ReviewRect): Boolean {
        if (wechatEmptyDraftVisible(lines, draft)) return true
        val app = frame.inspection.app.bounds
        val strip = composerSendStrip(frame, draft) ?: return false
        if (wechatSendLabelCount(lines, app, draft) != 0) return false
        val crop = recognizeCrop(frame.png, draft, scale = 3) ?: return false
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size) ?: return false
        return try {
            // Code security: an ambiguous editor needs positive placeholder evidence and no send control.
            (wechatGreenButtonCrop(app, strip, bitmap::getPixel) == null &&
                wechatCenteredEmptyDraftHint(lines, crop, draft, bitmap::getPixel)).also { confirmed ->
                if (confirmed) Log.i("SecondaryWechatReply", "editor_check=localized_empty_hint")
            }
        } finally { bitmap.recycle() }
    }

    suspend fun observe(expectedWindowId: Int, details: SecondaryReviewDetails,
                        regions: SecondaryReviewRegions, verifyComposer: Boolean = false,
                        draftReadbackVerified: Boolean? = null,
                        allowReplyEditorCrop: Boolean = false): SecondaryReviewResult {
        failureReason = "screen_unavailable"
        fun failed(diagnostic: WechatReviewDiagnostic, result: SecondaryReviewResult = SecondaryReviewResult.UNAVAILABLE): SecondaryReviewResult {
            failureReason = diagnostic.code
            Log.i("SecondaryReview", "stage=${details.stage.name} result=${diagnostic.code}")
            return result
        }
        val control = coroutineContext[DisplayControlContext] ?: return failed(WechatReviewDiagnostic.SCREEN_UNAVAILABLE)
        val displayId = control.activeDisplayId() ?: return failed(WechatReviewDiagnostic.SCREEN_UNAVAILABLE)
        val initial = captureReviewFrame(control, displayId, regions, allowEmptyWechat = true)
            ?: return failed(WechatReviewDiagnostic.FIRST_CAPTURE_UNAVAILABLE)
        if (initial.inspection.app.id != expectedWindowId || initial.inspection.app.packageName != "com.tencent.mm") {
            return failed(WechatReviewDiagnostic.WINDOW_CHANGED, SecondaryReviewResult.CHANGED)
        }
        val x = details.pointX
        val y = details.pointY
        if ((x == null) != (y == null)) return failed(WechatReviewDiagnostic.POINT_UNAVAILABLE)
        if (x != null && y != null) {
            val point = ReviewRect(x, y, x + 1, y + 1)
            if (!initial.inspection.app.bounds.contains(point) || initial.inspection.imeBounds.any { it.intersects(point) }) {
                return failed(WechatReviewDiagnostic.POINT_UNAVAILABLE)
            }
        }
        val initialLines = recognizeWithTitleRetry(initial, regions.title, details.contact)
            ?: return failed(WechatReviewDiagnostic.FIRST_OCR_UNAVAILABLE)
        delay(400)
        val next = captureReviewFrame(control, displayId, regions, allowEmptyWechat = true)
            ?: return failed(WechatReviewDiagnostic.SECOND_CAPTURE_UNAVAILABLE)
        val (first, second, firstLines) = if (initial.inspection == next.inspection) {
            Triple(initial, next, initialLines)
        } else {
            val checkingFocusedInput = details.stage == SecondaryReviewStage.AFTER_FOCUS ||
                details.stage == SecondaryReviewStage.ALREADY_FOCUSED
            if (!checkingFocusedInput || !initial.inspection.hasSameWindowLayout(next.inspection)) {
                return failed(WechatReviewDiagnostic.WINDOW_CHANGED, SecondaryReviewResult.CHANGED)
            }
            Log.i("SecondaryReview", "stage=${details.stage.name} action=resample_changed_tree")
            val nextLines = recognizeWithTitleRetry(next, regions.title, details.contact)
                ?: return failed(WechatReviewDiagnostic.FIRST_OCR_UNAVAILABLE)
            delay(400)
            val retry = captureReviewFrame(control, displayId, regions, allowEmptyWechat = true)
                ?: return failed(WechatReviewDiagnostic.SECOND_CAPTURE_UNAVAILABLE)
            if (next.inspection != retry.inspection) {
                return failed(WechatReviewDiagnostic.WINDOW_CHANGED, SecondaryReviewResult.CHANGED)
            }
            Triple(next, retry, nextLines)
        }
        val secondLines = recognizeWithTitleRetry(second, regions.title, details.contact) ?: return failed(WechatReviewDiagnostic.SECOND_OCR_UNAVAILABLE)
        val app = second.inspection.app.bounds
        if (!wechatRegionsPlausible(app, regions)) return failed(WechatReviewDiagnostic.REGIONS_UNAVAILABLE)
        if (verifyComposer) {
            val tolerance = (app.right - app.left) / 50
            fun sameComposer(frame: ReviewFrame): Boolean {
                val current = editorSurface(frame) ?: return false
                val previous = regions.draft
                return kotlin.math.abs(current.left - previous.left) <= tolerance &&
                    kotlin.math.abs(current.right - previous.right) <= tolerance &&
                    kotlin.math.abs(current.top - previous.top) <= tolerance &&
                    kotlin.math.abs(current.bottom - previous.bottom) <= tolerance
            }
            if (!sameComposer(first) || !sameComposer(second)) return failed(WechatReviewDiagnostic.REGIONS_UNAVAILABLE)
        }
        // Keep the crop as a separate recognition view: overlapping full-frame and crop
        // detections must not be concatenated as if they were separate draft text.
        suspend fun draftMatches(frame: ReviewFrame, lines: List<WechatOcrLine>): Boolean {
            if (wechatDraftMatches(lines, regions.draft, details.text)) return true
            val removeCaret = draftReadbackVerified != null
            val cropLines = recognizeCrop(frame.png, regions.draft, removeDraftCaret = removeCaret) ?: return false
            if (wechatDraftMatches(cropLines, regions.draft, details.text)) return true
            // Automatic replies can contain model-generated typography that OCR renders differently.
            if (!removeCaret) return false
            val enlarged = recognizeCrop(frame.png, regions.draft, scale = 3, removeDraftCaret = true) ?: return false
            return listOf(cropLines, enlarged).all { crop ->
                wechatDraftMatches(crop, regions.draft, details.text, normalizeQuotationMarks = true)
            }
        }
        if (details.stage == SecondaryReviewStage.BEFORE_SEND &&
            (!draftMatches(first, firstLines) || !draftMatches(second, secondLines))) {
            if (draftReadbackVerified != true || wechatEmptyDraftVisible(firstLines, regions.draft) ||
                wechatEmptyDraftVisible(secondLines, regions.draft)) return failed(WechatReviewDiagnostic.DRAFT_UNRECOGNIZED)
            val firstDraft = reviewRegionsHash(first.png, listOf(regions.draft), removeDraftCaret = true)
            val secondDraft = reviewRegionsHash(second.png, listOf(regions.draft), removeDraftCaret = true)
            if (firstDraft == null || secondDraft == null || !firstDraft.contentEquals(secondDraft)) {
                return failed(WechatReviewDiagnostic.DRAFT_UNRECOGNIZED)
            }
        }
        if (!wechatTitleMatches(firstLines, regions.title, details.contact) ||
            !wechatTitleMatches(secondLines, regions.title, details.contact)) {
            return failed(WechatReviewDiagnostic.TITLE_UNRECOGNIZED)
        }
        suspend fun emptyDraft(frame: ReviewFrame, lines: List<WechatOcrLine>): Boolean =
            if (allowReplyEditorCrop) replyEditorEmpty(frame, lines, regions.draft)
            else wechatEmptyDraftVisible(lines, regions.draft)
        val checkingEmptyDraft = details.stage in setOf(SecondaryReviewStage.BEFORE_INPUT,
            SecondaryReviewStage.AFTER_FOCUS, SecondaryReviewStage.ALREADY_FOCUSED)
        if (checkingEmptyDraft && (!emptyDraft(first, firstLines) || !emptyDraft(second, secondLines))) {
            return failed(WechatReviewDiagnostic.INPUT_NOT_EMPTY)
        }
        suspend fun sendMatches(frame: ReviewFrame, lines: List<WechatOcrLine>): Boolean {
            val px = details.pointX ?: return false
            val py = details.pointY ?: return false
            if (wechatSendPointMatches(lines, app, regions.draft, px, py)) return true
            // A full-frame detection elsewhere or multiple detections is a conflict, not a missed label.
            if (wechatSendLabelCount(lines, app, regions.draft) != 0) return false
            val strip = recognizeComposerSendStrip(frame, regions.draft)
            if (strip != null && wechatSendLabelCount(strip, app, regions.draft) != 0) {
                return wechatSendPointMatches(strip, app, regions.draft, px, py)
            }
            val crop = wechatSendCrop(app, regions.draft, px, py) ?: return false
            val cropLines = recognizeCrop(frame.png, crop) ?: return false
            return wechatSendPointMatches(cropLines, app, regions.draft, px, py)
        }
        if (details.stage == SecondaryReviewStage.BEFORE_SEND &&
            (!sendMatches(first, firstLines) || !sendMatches(second, secondLines))) {
            return failed(WechatReviewDiagnostic.SEND_BUTTON_UNRECOGNIZED)
        }
        if (details.stage == SecondaryReviewStage.AFTER_SEND) {
            val diagnostic = evaluateWechatAfterSendEvidence(beforeSend, firstLines, secondLines, app, regions,
                details.text, beforeSendImage != null) { from, to, rectangles ->
                fun png(frame: WechatEvidenceFrame): ByteArray? = when (frame) {
                    WechatEvidenceFrame.BEFORE_SEND -> beforeSendImage
                    WechatEvidenceFrame.FIRST_AFTER -> first.png
                    WechatEvidenceFrame.SECOND_AFTER -> second.png
                }
                val firstPng = png(from)
                val secondPng = png(to)
                val firstHash = firstPng?.let { reviewRegionsHash(it, rectangles) }
                val secondHash = secondPng?.let { reviewRegionsHash(it, rectangles) }
                if (firstHash == null || secondHash == null) null else firstHash.contentEquals(secondHash)
            }
            if (diagnostic != WechatReviewDiagnostic.CONFIRMED) {
                val result = if (diagnostic == WechatReviewDiagnostic.COUNTS_CHANGED ||
                    diagnostic == WechatReviewDiagnostic.HASH_CHANGED) SecondaryReviewResult.CHANGED else SecondaryReviewResult.UNAVAILABLE
                return failed(diagnostic, result)
            }
            failureReason = diagnostic.code
            Log.i("SecondaryReview", "stage=${details.stage.name} result=${diagnostic.code}")
            return SecondaryReviewResult.CONFIRMED
        }
        if (wechatVoiceModeVisible(firstLines, regions.draft) || wechatVoiceModeVisible(secondLines, regions.draft)) {
            return failed(WechatReviewDiagnostic.MESSAGE_EVIDENCE_UNAVAILABLE)
        }
        val counts1 = wechatMessageCounts(firstLines, app, regions, details.text)
        val counts2 = wechatMessageCounts(secondLines, app, regions, details.text)
        if (details.stage == SecondaryReviewStage.BEFORE_SEND && counts1 != counts2) {
            return failed(WechatReviewDiagnostic.COUNTS_CHANGED, SecondaryReviewResult.CHANGED)
        }
        // Chat content can animate while the user is only focusing the editor. The title and
        // input checks above, together with the same inspected window, guard these stages.
        val stable = if (checkingEmptyDraft) {
            listOf(regions.title)
        } else reviewRegionsOutsideDraft(app, regions.draft) ?: return failed(WechatReviewDiagnostic.REGIONS_UNAVAILABLE)
        val firstHash = reviewRegionsHash(first.png, stable) ?: return failed(WechatReviewDiagnostic.HASH_UNAVAILABLE)
        val secondHash = reviewRegionsHash(second.png, stable) ?: return failed(WechatReviewDiagnostic.HASH_UNAVAILABLE)
        if (!firstHash.contentEquals(secondHash)) return failed(WechatReviewDiagnostic.HASH_CHANGED, SecondaryReviewResult.CHANGED)
        if (details.stage == SecondaryReviewStage.BEFORE_SEND) {
            beforeSend = secondLines
            beforeSendImage = second.png
            beforeSendRegions = regions
        }
        failureReason = WechatReviewDiagnostic.CONFIRMED.code
        Log.i("SecondaryReview", "stage=${details.stage.name} result=${WechatReviewDiagnostic.CONFIRMED.code}")
        return SecondaryReviewResult.CONFIRMED
    }

    private suspend fun recognize(png: ByteArray): List<WechatOcrLine>? {
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        return try { recognize(bitmap) } finally { bitmap.recycle() }
    }

    private suspend fun recognizeWithTitleRetry(frame: ReviewFrame, title: ReviewRect, contact: String): List<WechatOcrLine>? {
        val lines = recognize(frame.png) ?: return null
        if (wechatTitleMatches(lines, title, contact)) return lines
        val withTitleBand = lines + recognizeCrop(frame.png, title).orEmpty()
        if (wechatTitleMatches(withTitleBand, title, contact)) return withTitleBand
        val centered = recognizeTitleCenter(frame.png, wechatTitleBand(frame.inspection.app.bounds))
        return withTitleBand + centered.filter { title.contains(it.bounds) }
    }

    private suspend fun recognizeTitleCenter(png: ByteArray, band: ReviewRect): List<WechatOcrLine> {
        val width = band.right - band.left
        val crop = band.copy(left = band.left + width / 8, right = band.right - width / 8)
        val edge = maxOf(1, width / 40)
        // Leave room for the complete name on both sides of the cropped text.
        return recognizeCrop(png, crop, scale = 3).orEmpty().filter {
            it.bounds.left >= crop.left + edge && it.bounds.right <= crop.right - edge
        }
    }

    private suspend fun recognizeCrop(png: ByteArray, region: ReviewRect, normalizeGreenButton: Boolean = false,
                                      scale: Int = 2, removeDraftCaret: Boolean = false): List<WechatOcrLine>? {
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        return try {
            val screen = ReviewRect(0, 0, bitmap.width, bitmap.height)
            if (!screen.contains(region)) return null
            val width = region.right - region.left
            val height = region.bottom - region.top
            if (width.toLong() * height * scale * scale > 16_000_000L) return null
            val original = Bitmap.createBitmap(bitmap, region.left, region.top, width, height)
            try {
                val cropped = when {
                    normalizeGreenButton -> greenButtonWithDarkText(original)
                    removeDraftCaret -> {
                        val pixels = IntArray(width * height)
                        original.getPixels(pixels, 0, width, 0, 0, width, height)
                        for (index in pixels.indices) pixels[index] = wechatDraftPixelWithoutCaret(pixels[index])
                        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                    }
                    else -> original
                }
                try {
                    val scaled = Bitmap.createScaledBitmap(cropped, width * scale, height * scale, true)
                    try {
                        val retry = recognize(scaled) ?: return null
                        retry.mapNotNull { mapWechatTitleCropLine(it, region, scale) }
                    } finally { if (scaled !== cropped) scaled.recycle() }
                } finally { if (cropped !== original) cropped.recycle() }
            } finally { if (original !== bitmap) original.recycle() }
        } finally { bitmap.recycle() }
    }

    private fun greenButtonWithDarkText(button: Bitmap): Bitmap {
        val width = button.width
        val height = button.height
        val pixels = IntArray(width * height) { Color.WHITE }
        val side = width / 10
        val vertical = height / 6
        for (y in vertical until height - vertical) {
            for (x in side until width - side) {
                // The bright strokes have a much higher red level than the green background.
                val shade = 255 - ((Color.red(button.getPixel(x, y)) - 55) * 2).coerceIn(0, 255)
                pixels[y * width + x] = Color.rgb(shade, shade, shade)
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private suspend fun recognize(bitmap: Bitmap): List<WechatOcrLine>? {
        return try {
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000) { ocr.recognize(bitmap) } ?: return null
            if (result.status != OcrStatus.COMPLETE) return null
            result.lines.filter { it.confidence == null || it.confidence >= 0.4f }.map {
                WechatOcrLine(it.text, ReviewRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom), it.engine.name)
            }
        } catch (_: IllegalArgumentException) { null }
    }
}

internal fun isFreshReviewScreenshot(timestampMillis: Long, nowMillis: Long, requestedAtMillis: Long,
                                     confirmedAtMillis: Long?): Boolean =
    timestampMillis >= requestedAtMillis && (confirmedAtMillis == null || timestampMillis > confirmedAtMillis) &&
        nowMillis >= timestampMillis && nowMillis - timestampMillis <= 2_000

private suspend fun captureReviewFrame(control: DisplayControlContext, displayId: Int,
                                       regions: SecondaryReviewRegions?,
                                       confirmedAtMillis: Long? = null,
                                       allowEmptyWechat: Boolean = false): ReviewFrame? {
    repeat(3) { attempt ->
        when (val result = captureReviewFrameOnce(control, displayId, regions, confirmedAtMillis, allowEmptyWechat)) {
            is ReviewCapture.Success -> return result.frame
            ReviewCapture.Unavailable -> return null
            ReviewCapture.BoundsUnavailable -> if (attempt < 2) delay(700)
        }
    }
    return null
}

private suspend fun captureReviewFrameOnce(control: DisplayControlContext, displayId: Int,
                                           regions: SecondaryReviewRegions?,
                                           confirmedAtMillis: Long?, allowEmptyWechat: Boolean): ReviewCapture {
    fun unavailable(stage: String): ReviewCapture {
        Log.w("SecondaryReview", "Frame unavailable at $stage")
        return ReviewCapture.Unavailable
    }
    if (control.activeDisplayId() != displayId) return unavailable("active display")
    val inspection = inspectSecondaryReviewWindows(displayId, regions, allowEmptyWechat) ?: return unavailable("window inspection")
    val service = AccessibilityCoreService.instance ?: return unavailable("accessibility service")
    val requestedAt = SystemClock.uptimeMillis()
    val frame = service.takeTimedScreenshot(displayId) ?: return unavailable("screenshot")
    val bytes = try {
        if (!isFreshReviewScreenshot(frame.timestampMillis, SystemClock.uptimeMillis(), requestedAt,
                confirmedAtMillis)) return unavailable("screenshot timestamp")
        val source = frame.bitmap
        val app = inspection.app.bounds
        val screen = ReviewRect(0, 0, source.width, source.height)
        if (!screen.contains(app) || inspection.imeBounds.any { !screen.contains(it) }) {
            Log.w("SecondaryReview", "Screenshot ${source.width}x${source.height} does not contain app bounds $app")
            return ReviewCapture.BoundsUnavailable
        }
        withContext(Dispatchers.Default) {
            val masked = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(masked)
                canvas.drawColor(Color.BLACK)
                val appRect = Rect(app.left, app.top, app.right, app.bottom)
                canvas.drawBitmap(source, appRect, appRect, null)
                val paint = Paint().apply { color = Color.BLACK }
                inspection.imeBounds.forEach { canvas.drawRect(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat(), paint) }
                ByteArrayOutputStream().use { stream ->
                    if (!masked.compress(Bitmap.CompressFormat.PNG, 100, stream)) null else stream.toByteArray()
                }
            } finally {
                masked.recycle()
            }
        } ?: return unavailable("frame encoding or bounds")
    } finally { frame.bitmap.recycle() }
    if (control.activeDisplayId() != displayId || AccessibilityCoreService.instance !== service ||
        inspectSecondaryReviewWindows(displayId, regions, allowEmptyWechat) != inspection) return unavailable("window changed")
    return ReviewCapture.Success(ReviewFrame(inspection, bytes, MessageDigest.getInstance("SHA-256").digest(bytes)))
}

/** Must be followed by action-specific identity and input validation by the caller. */
internal suspend fun requestSecondaryScreenReview(
    expectedPackage: String,
    expectedWindowId: Int,
    details: SecondaryReviewDetails,
    regions: SecondaryReviewRegions,
    timeoutMillis: Long = 60_000,
    allowEmptyWechat: Boolean = false,
): SecondaryReviewResult {
    val control = coroutineContext[DisplayControlContext] ?: return SecondaryReviewResult.UNAVAILABLE
    val coordinator = coroutineContext[SecondaryReviewCoordinator] ?: return SecondaryReviewResult.UNAVAILABLE
    val displayId = control.activeDisplayId() ?: return SecondaryReviewResult.UNAVAILABLE
    if (allowEmptyWechat && expectedPackage != "com.tencent.mm") return SecondaryReviewResult.UNAVAILABLE
    val before = captureReviewFrame(control, displayId, regions, allowEmptyWechat = allowEmptyWechat) ?: return SecondaryReviewResult.UNAVAILABLE
    if (before.inspection.app.id != expectedWindowId || before.inspection.app.packageName != expectedPackage) return SecondaryReviewResult.CHANGED
    val x = details.pointX
    val y = details.pointY
    if (x != null && y != null) {
        val p = ReviewRect(x, y, x + 1, y + 1)
        if (!before.inspection.app.bounds.contains(p) || before.inspection.imeBounds.any { it.intersects(p) }) return SecondaryReviewResult.UNAVAILABLE
    }
    val started = SystemClock.elapsedRealtime()
    val marked = when {
        allowEmptyWechat && details.stage == SecondaryReviewStage.AFTER_SEND ->
            comparisonReviewImage(coordinator.beforeSendImage() ?: return SecondaryReviewResult.UNAVAILABLE, before.png)
                ?: return SecondaryReviewResult.UNAVAILABLE
        allowEmptyWechat && details.stage in setOf(SecondaryReviewStage.BEFORE_INPUT, SecondaryReviewStage.AFTER_FOCUS,
            SecondaryReviewStage.ALREADY_FOCUSED, SecondaryReviewStage.BEFORE_SEND) ->
            markReviewPoint(before.png, details.pointX, details.pointY, regions)
            ?: return SecondaryReviewResult.UNAVAILABLE
        else -> before.png
    }
    val decision = coordinator.awaitConfirmation(marked, details, timeoutMillis)
    if (decision?.accepted != true) return SecondaryReviewResult.DECLINED
    if (SystemClock.elapsedRealtime() - started !in 0..timeoutMillis) return SecondaryReviewResult.CHANGED
    // Android rate-limits screenshots; also ensure the capture cannot share the confirmation millisecond.
    delay(400)
    val after = captureReviewFrame(control, displayId, regions, decision.decidedAtUptimeMillis, allowEmptyWechat) ?: return SecondaryReviewResult.CHANGED
    val samePicture = when {
        allowEmptyWechat && details.stage == SecondaryReviewStage.BEFORE_SEND && x != null && y != null -> {
            val first = reviewRegionsHash(before.png, listOf(regions.title, ReviewRect(x - 30, y - 30, x + 31, y + 31)))
            val second = reviewRegionsHash(after.png, listOf(regions.title, ReviewRect(x - 30, y - 30, x + 31, y + 31)))
            first != null && second != null && first.contentEquals(second)
        }
        allowEmptyWechat && details.stage in setOf(SecondaryReviewStage.BEFORE_INPUT, SecondaryReviewStage.AFTER_FOCUS,
            SecondaryReviewStage.ALREADY_FOCUSED, SecondaryReviewStage.AFTER_SEND) -> {
            val stableRegions = reviewRegionsOutsideDraft(before.inspection.app.bounds, regions.draft)
                ?: return SecondaryReviewResult.UNAVAILABLE
            val first = reviewRegionsHash(before.png, stableRegions)
            val second = reviewRegionsHash(after.png, stableRegions)
            first != null && second != null && first.contentEquals(second)
        }
        else -> before.hash.contentEquals(after.hash)
    }
    if (before.inspection != after.inspection || !samePicture) return SecondaryReviewResult.CHANGED
    if (allowEmptyWechat && details.stage == SecondaryReviewStage.BEFORE_SEND) coordinator.setBeforeSendImage(after.png)
    return SecondaryReviewResult.CONFIRMED
}

private fun comparisonReviewImage(before: ByteArray, after: ByteArray): ByteArray? {
    val first = android.graphics.BitmapFactory.decodeByteArray(before, 0, before.size) ?: return null
    val second = android.graphics.BitmapFactory.decodeByteArray(after, 0, after.size)
    if (second == null) { first.recycle(); return null }
    return try {
        if (first.width != second.width || first.height != second.height) return null
        val joined = Bitmap.createBitmap(first.width * 2, first.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(joined)
            canvas.drawBitmap(first, 0f, 0f, null)
            canvas.drawBitmap(second, first.width.toFloat(), 0f, null)
            ByteArrayOutputStream().use { if (joined.compress(Bitmap.CompressFormat.PNG, 100, it)) it.toByteArray() else null }
        } finally { joined.recycle() }
    } finally { first.recycle(); second.recycle() }
}

private fun reviewRegionsHash(png: ByteArray, regions: List<ReviewRect>, removeDraftCaret: Boolean = false,
                              normalizeCaretIn: ReviewRect? = null): ByteArray? {
    val bitmap = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
    return try {
        val screen = ReviewRect(0, 0, bitmap.width, bitmap.height)
        val clipped = regions.map { ReviewRect(it.left.coerceAtLeast(0), it.top.coerceAtLeast(0),
            it.right.coerceAtMost(bitmap.width), it.bottom.coerceAtMost(bitmap.height)) }
        if (clipped.any { !screen.contains(it) }) return null
        hashReviewedPixels(clipped) { rect, line, row ->
            bitmap.getPixels(row, 0, row.size, rect.left, line, row.size, 1)
            if (removeDraftCaret) {
                for (index in row.indices) row[index] = wechatDraftPixelWithoutCaret(row[index])
            } else if (normalizeCaretIn != null && line in normalizeCaretIn.top until normalizeCaretIn.bottom) {
                val start = maxOf(rect.left, normalizeCaretIn.left)
                val end = minOf(rect.right, normalizeCaretIn.right)
                for (x in start until end) row[x - rect.left] = wechatDraftPixelWithoutCaret(row[x - rect.left])
            }
        }
    } finally { bitmap.recycle() }
}

internal fun hashReviewedPixels(regions: List<ReviewRect>, readRow: (ReviewRect, Int, IntArray) -> Unit): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    for (rect in regions) {
        val row = IntArray(rect.right - rect.left)
        val bytes = ByteArray(row.size * Int.SIZE_BYTES)
        val packedPixels = java.nio.ByteBuffer.wrap(bytes).asIntBuffer()
        for (line in rect.top until rect.bottom) {
            readRow(rect, line, row)
            packedPixels.clear()
            packedPixels.put(row)
            hash.update(bytes)
        }
    }
    return hash.digest()
}

private fun markReviewPoint(png: ByteArray, x: Int?, y: Int?, regions: SecondaryReviewRegions): ByteArray? {
    val original = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
    val bitmap = original.copy(Bitmap.Config.ARGB_8888, true)
    original.recycle()
    if (bitmap == null) return null
    return try {
        if ((x == null) != (y == null) || (x != null && (x !in 0 until bitmap.width || y!! !in 0 until bitmap.height))) return null
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLUE; style = Paint.Style.STROKE; strokeWidth = 6f }
        val canvas = Canvas(bitmap)
        val title = regions.title
        canvas.drawRect(title.left.toFloat(), title.top.toFloat(), title.right.toFloat(), title.bottom.toFloat(), paint)
        val draft = regions.draft
        paint.color = Color.GREEN
        canvas.drawRect(draft.left.toFloat(), draft.top.toFloat(), draft.right.toFloat(), draft.bottom.toFloat(), paint)
        if (x != null && y != null) {
            paint.color = Color.RED
            canvas.drawCircle(x.toFloat(), y.toFloat(), 24f, paint)
        }
        ByteArrayOutputStream().use { if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) it.toByteArray() else null }
    } finally { bitmap.recycle() }
}
