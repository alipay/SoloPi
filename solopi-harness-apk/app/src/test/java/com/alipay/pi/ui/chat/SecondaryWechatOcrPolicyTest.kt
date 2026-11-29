package com.alipay.pi.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryWechatOcrPolicyTest {
    private val app = ReviewRect(0, 0, 1000, 2000)
    private val regions = SecondaryReviewRegions(ReviewRect(200, 0, 800, 100), ReviewRect(100, 1800, 800, 1900))
    private fun line(text: String, rect: ReviewRect, engine: String = "CHINESE") = WechatOcrLine(text, rect, engine)
    private val title = line("林星（青禾）", ReviewRect(300, 20, 700, 70))
    private val draft = line("稍后回复你", ReviewRect(120, 1820, 600, 1870))
    private val send = line("发送", ReviewRect(850, 1820, 950, 1870))
    private val message = line("稍后回复你", ReviewRect(600, 1500, 950, 1550))

    @Test fun diagnosticsAreFiniteDistinctAndContainNoOcrData() {
        val codes = WechatReviewDiagnostic.entries.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        assertTrue(codes.all { it.matches(Regex("[a-z_]+")) })
        assertTrue(codes.contains("message_counts_changed"))
        assertTrue(codes.contains("candidate_missing_or_unchanged"))
    }

    @Test fun titleRequiresExactNameAndDeduplicatesOverlappingEngines() {
        assertTrue(wechatTitleMatches(listOf(title, title.copy(engine = "LATIN")), regions.title, "林星（青禾）"))
        assertFalse(wechatTitleMatches(listOf(title.copy(text = "林星(青木)")), regions.title, "林星（青禾）"))
        assertFalse(wechatTitleMatches(listOf(title, title.copy(bounds = ReviewRect(300, 72, 700, 99))), regions.title, "林星（青禾）"))
        assertFalse(wechatTitleMatches(listOf(title, line("(3)", ReviewRect(710, 20, 760, 70))), regions.title, "林星（青禾）"))
        val spaced = title.copy(text = "A B")
        assertTrue(wechatTitleMatches(listOf(spaced), regions.title, " A B "))
        assertFalse(wechatTitleMatches(listOf(spaced), regions.title, "AB"))
    }

    @Test fun enlargedTitleCropMapsBackAndStillRequiresExactUnambiguousTitle() {
        val cropTitle = line("林星（青禾）", ReviewRect(200, 40, 1000, 140))
        val mapped = mapWechatTitleCropLine(cropTitle, regions.title)!!
        assertEquals(title.bounds, mapped.bounds)
        val originalMisread = title.copy(text = "林星（青木）")
        assertTrue(wechatTitleMatches(listOf(originalMisread, mapped), regions.title, "林星（青禾）"))
        assertFalse(wechatTitleMatches(listOf(originalMisread, mapped, line("(3)", ReviewRect(710, 20, 760, 70))), regions.title, "林星（青禾）"))
        assertFalse(wechatTitleMatches(listOf(originalMisread, mapped.copy(text = "林星（青木）")), regions.title, "林星（青禾）"))
        assertNull(mapWechatTitleCropLine(cropTitle.copy(bounds = ReviewRect(-1, 0, 10, 10)), regions.title))
        assertNull(mapWechatTitleCropLine(cropTitle.copy(bounds = ReviewRect(0, 0, 1201, 10)), regions.title))
        assertEquals(ReviewRect(200, 0, 201, 1), mapWechatTitleCropLine(
            cropTitle.copy(bounds = ReviewRect(1, 1, 2, 2)), regions.title)!!.bounds)
        assertEquals(title.bounds, mapWechatTitleCropLine(
            cropTitle.copy(bounds = ReviewRect(301, 61, 1500, 209)), regions.title, scale = 3)!!.bounds)
        assertNull(mapWechatTitleCropLine(
            cropTitle.copy(bounds = ReviewRect(0, 0, 1801, 12)), regions.title, scale = 3))
    }

    @Test fun draftAndSendNeedCorrectRegionsAndUniqueButton() {
        assertTrue(wechatDraftMatches(listOf(draft), regions.draft, "稍后回复你"))
        assertFalse(wechatDraftMatches(listOf(message), regions.draft, "稍后回复你"))
        assertTrue(wechatSendPointMatches(listOf(send, send.copy(engine = "LATIN")), app, regions.draft, 900, 1840))
        assertFalse(wechatSendPointMatches(listOf(send, send.copy(bounds = ReviewRect(850, 1760, 950, 1800))), app, regions.draft, 900, 1840))
        assertFalse(wechatSendPointMatches(listOf(send), app, regions.draft, 500, 1840))
        assertTrue(wechatVoiceModeVisible(listOf(line("按住 说话", regions.draft)), regions.draft))
        assertFalse(wechatVoiceModeVisible(listOf(line("可按住转文字", regions.draft)), regions.draft))
        assertFalse(wechatVoiceModeVisible(listOf(line("按住 转文字", ReviewRect(0, 500, 200, 550))), regions.draft))
    }

    @Test fun enlargedDraftCropRequiresExactTextWithNoExtraContent() {
        val crop = line("示例消息", ReviewRect(40, 40, 440, 140))
        val mapped = mapWechatTitleCropLine(crop, regions.draft)!!
        assertEquals(ReviewRect(120, 1820, 320, 1870), mapped.bounds)
        assertTrue(wechatDraftMatches(listOf(mapped), regions.draft, "示例消息"))
        assertTrue(wechatDraftMatches(listOf(mapped, line("|", ReviewRect(330, 1820, 340, 1870))), regions.draft, "示例消息"))
        assertFalse(wechatDraftMatches(listOf(mapped, line("多余", ReviewRect(350, 1820, 410, 1870))), regions.draft, "示例消息"))
        assertFalse(wechatDraftMatches(listOf(mapped.copy(text = "示例信息")), regions.draft, "示例消息"))
        assertFalse(wechatDraftMatches(listOf(mapped, line("多余", ReviewRect(90, 1820, 110, 1870))), regions.draft, "示例消息"))
        assertNull(mapWechatTitleCropLine(crop.copy(bounds = ReviewRect(0, 0, 1401, 10)), regions.draft))
    }

    @Test fun draftTypographyNormalizationKeepsAllWordsAndDigits() {
        val observed = listOf(draft.copy(text = "收到‘编号12’。"))
        assertFalse(wechatDraftMatches(observed, regions.draft, "收到`编号12`."))
        assertTrue(wechatDraftMatches(observed, regions.draft, "收到`编号12`.", normalizeQuotationMarks = true))
        assertFalse(wechatDraftMatches(observed, regions.draft, "收到`编号13`.", normalizeQuotationMarks = true))
    }

    @Test fun draftCaretAndPaperMatchWhileDarkTextRemainsVisible() {
        assertEquals(0xffffffff.toInt(), wechatDraftPixelWithoutCaret(0xff07c160.toInt()))
        assertEquals(0xffffffff.toInt(), wechatDraftPixelWithoutCaret(0xfffefefd.toInt()))
        assertEquals(0xff222222.toInt(), wechatDraftPixelWithoutCaret(0xff222222.toInt()))
    }

    @Test fun sendCropStaysNearPointAndUniqueMappedButtonMustContainPoint() {
        val crop = wechatSendCrop(app, regions.draft, 900, 1840)!!
        assertEquals(ReviewRect(700, 1700, 1000, 2000), crop)
        val label = mapWechatTitleCropLine(line("发送", ReviewRect(300, 240, 500, 340)), crop)!!
        assertEquals(send.bounds, label.bounds)
        assertTrue(wechatSendPointMatches(listOf(label), app, regions.draft, 900, 1840))
        assertFalse(wechatSendPointMatches(listOf(label), app, regions.draft, 960, 1840))
        assertFalse(wechatSendPointMatches(listOf(label, label.copy(bounds = ReviewRect(850, 1760, 950, 1800))), app, regions.draft, 900, 1840))
        assertNull(wechatSendCrop(app, regions.draft, 400, 1840))
        assertNull(wechatSendCrop(app, regions.draft, 900, 1500))
        assertNull(wechatSendCrop(app, regions.draft, 900, 2000))
        assertNull(wechatSendCrop(app, regions.draft, 500, 1850))
        assertNull(mapWechatTitleCropLine(line("发送", ReviewRect(0, 0, 601, 10)), crop))
    }

    @Test fun emptyDraftAllowsOnlyKnownHintsAndRejectsRealTextOrVoiceMode() {
        assertTrue(wechatEmptyDraftVisible(emptyList(), regions.draft))
        assertTrue(wechatEmptyDraftVisible(listOf(draft.copy(text = "|可按住转文字")), regions.draft))
        assertTrue(wechatEmptyDraftVisible(listOf(draft.copy(text = "请输入消息")), regions.draft))
        assertTrue(wechatEmptyDraftVisible(listOf(draft.copy(text = "|")), regions.draft))
        assertFalse(wechatEmptyDraftVisible(listOf(draft), regions.draft))
        assertFalse(wechatEmptyDraftVisible(listOf(draft.copy(text = "|可按住转文字你好吗")), regions.draft))
        assertFalse(wechatEmptyDraftVisible(listOf(draft.copy(text = "按住说话")), regions.draft))
        assertFalse(wechatEmptyDraftVisible(listOf(draft.copy(bounds = ReviewRect(90, 1820, 120, 1870))), regions.draft))
        assertFalse(wechatEmptyDraftVisible(emptyList(), ReviewRect(0, 0, 0, 0)))
    }

    @Test fun localizedEmptyHintRequiresCenteredGrayTextAndNoAdditionalDraftText() {
        val field = ReviewRect(144, 2406, 939, 2522)
        val hint = line("可按住 转文字", ReviewRect(409, 2437, 674, 2483))
        val misread = hint.copy(text = "可按住转文宇")
        val grayPrompt: (Int, Int) -> Int = { x, _ ->
            if (x == 490) 0xffcccccc.toInt() else 0xffffffff.toInt()
        }
        val darkDraft: (Int, Int) -> Int = { x, _ ->
            if (x == 490) 0xff222222.toInt() else 0xffffffff.toInt()
        }
        val extraText = line("先留着", ReviewRect(168, 2437, 295, 2483))
        val leftAligned = hint.copy(bounds = ReviewRect(168, 2437, 433, 2483))

        assertFalse(wechatEmptyDraftVisible(listOf(misread), field))
        assertTrue(wechatCenteredEmptyDraftHint(listOf(misread), listOf(hint), field, grayPrompt))
        assertFalse(wechatCenteredEmptyDraftHint(listOf(misread), listOf(hint), field, darkDraft))
        assertFalse(wechatCenteredEmptyDraftHint(listOf(extraText), listOf(hint), field, grayPrompt))
        assertFalse(wechatCenteredEmptyDraftHint(emptyList(), listOf(leftAligned), field, grayPrompt))
        assertFalse(wechatCenteredEmptyDraftHint(listOf(misread), emptyList(), field, grayPrompt))
    }

    @Test fun existingMessageDoesNotProveSendAndDraftMustDisappear() {
        val second = message.copy(bounds = ReviewRect(600, 1600, 950, 1650))
        assertFalse(wechatNewMessageObserved(listOf(message), listOf(message), app, regions, "稍后回复你"))
        assertTrue(wechatNewMessageObserved(listOf(message), listOf(message, second), app, regions, "稍后回复你"))
        assertFalse(wechatNewMessageObserved(listOf(message), listOf(message, second, draft), app, regions, "稍后回复你"))
        assertFalse(wechatNewMessageObserved(listOf(message), listOf(message, second.copy(engine = "LATIN")), app, regions, "稍后回复你"))
        assertTrue(wechatNewMessageObserved(listOf(title), listOf(title, message), app, regions, "稍后回复你"))
    }

    @Test fun separateMessagesCannotBeJoinedToProveASend() {
        val firstHalf = message.copy(text = "稍后", bounds = ReviewRect(600, 1500, 800, 1550))
        val secondHalf = message.copy(text = "回复你", bounds = ReviewRect(600, 1600, 850, 1650))
        assertFalse(wechatNewMessageObserved(listOf(title), listOf(title, firstHalf, secondHalf), app, regions, "稍后回复你"))
        val longer = message.copy(text = "前缀稍后回复你后缀")
        assertFalse(wechatNewMessageObserved(listOf(title), listOf(title, longer), app, regions, "稍后回复你"))
        assertTrue(wechatNewMessageObserved(listOf(title), listOf(title, message), app, regions, "稍后回复你"))
    }

    @Test fun stableMessageAnchorIsRequiredAndMustNotMoveOrDisappear() {
        val anchor = line("之前的聊天内容", ReviewRect(600, 1200, 950, 1250))
        fun anchors(before: List<WechatOcrLine>, after: List<WechatOcrLine>) =
            wechatStableMessageAnchors(before, after, app, regions, "稍后回复你", message.bounds)
        assertEquals(listOf(anchor.bounds), anchors(listOf(anchor), listOf(anchor, message)))
        assertTrue(wechatNewMessageObserved(listOf(anchor), listOf(anchor, message), app, regions, "稍后回复你"))
        assertTrue(anchors(listOf(anchor), listOf(anchor.copy(bounds = ReviewRect(600, 1100, 950, 1150)), message)).isEmpty())
        assertTrue(anchors(listOf(anchor), listOf(message)).isEmpty())
        assertTrue(anchors(emptyList(), listOf(message)).isEmpty())
        assertTrue(anchors(listOf(message.copy(bounds = anchor.bounds)), listOf(message.copy(bounds = anchor.bounds), message)).isEmpty())
        assertTrue(anchors(listOf(anchor, anchor.copy(bounds = ReviewRect(600, 1300, 950, 1350))), listOf(anchor, message)).isEmpty())
        assertTrue(anchors(listOf(anchor), listOf(anchor.copy(engine = "LATIN"), message)).isEmpty())
        assertTrue(anchors(listOf(anchor.copy(bounds = ReviewRect(600, 1600, 950, 1650))),
            listOf(anchor.copy(bounds = ReviewRect(600, 1600, 950, 1650)), message)).isEmpty())
    }

    @Test fun afterSendEvidenceRequiresStableFramesAndAnUnmovedChatAnchor() {
        val anchor = line("之前的聊天内容", ReviewRect(600, 1200, 950, 1250))
        val moved = anchor.copy(bounds = ReviewRect(600, 1100, 950, 1150))
        fun evaluate(before: List<WechatOcrLine>?, first: List<WechatOcrLine>, second: List<WechatOcrLine>,
                     pixels: (WechatEvidenceFrame, WechatEvidenceFrame, List<ReviewRect>) -> Boolean? = { a, b, rects ->
                         if (a == WechatEvidenceFrame.FIRST_AFTER && b == WechatEvidenceFrame.SECOND_AFTER) true
                         else rects.single() == anchor.bounds
                     }) = evaluateWechatAfterSendEvidence(before, first, second, app, regions, "稍后回复你", true, pixels)
        assertEquals(WechatReviewDiagnostic.CONFIRMED, evaluate(listOf(anchor), listOf(anchor, message), listOf(anchor, message)))
        assertEquals(WechatReviewDiagnostic.MESSAGE_EVIDENCE_UNAVAILABLE,
            evaluate(listOf(anchor, message), listOf(anchor, message), listOf(anchor, message)))
        assertEquals(WechatReviewDiagnostic.CANDIDATE_UNCHANGED,
            evaluate(listOf(anchor), listOf(moved, message), listOf(moved, message)))
        assertEquals(WechatReviewDiagnostic.CANDIDATE_UNCHANGED, evaluate(listOf(title), listOf(title, message), listOf(title, message)))
        assertEquals(WechatReviewDiagnostic.MESSAGE_EVIDENCE_UNAVAILABLE, evaluate(emptyList(), listOf(message), listOf(message)))
        assertEquals(WechatReviewDiagnostic.MESSAGE_EVIDENCE_UNAVAILABLE,
            evaluate(listOf(anchor), listOf(anchor), listOf(anchor, message)))
        assertEquals(WechatReviewDiagnostic.CANDIDATE_UNCHANGED,
            evaluate(listOf(anchor), listOf(anchor, message), listOf(anchor, message)) { _, _, _ -> true })
        assertEquals(WechatReviewDiagnostic.HASH_CHANGED,
            evaluate(listOf(anchor), listOf(anchor, message), listOf(anchor, message)) { _, _, _ -> false })
        assertEquals(WechatReviewDiagnostic.HASH_UNAVAILABLE,
            evaluate(listOf(anchor), listOf(anchor, message), listOf(anchor, message)) { _, _, _ -> null })
    }

    @Test fun titleCannotBeAnArbitraryChatMessageRegion() {
        assertTrue(wechatRegionsPlausible(app, regions))
        assertFalse(wechatRegionsPlausible(app, SecondaryReviewRegions(ReviewRect(100, 700, 800, 800), regions.draft)))
        assertFalse(wechatRegionsPlausible(app, SecondaryReviewRegions(regions.title, ReviewRect(100, 100, 800, 200))))
    }
}
