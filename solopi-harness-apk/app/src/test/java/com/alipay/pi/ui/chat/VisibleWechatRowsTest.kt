package com.alipay.pi.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleWechatRowsTest {
    private val viewport = ReviewRect(0, 200, 1080, 850)
    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        VisibleWechatLine(text, ReviewRect(left, top, right, bottom))
    private fun lines() = listOf(
        line("小林", 207, 309, 337, 353),
        line("19:11", 959, 311, 1034, 334),
        line("青禾曾分享一张图片", 194, 371, 991, 412),
        line("林星（青禾）", 206, 504, 449, 548),
        line("20:09", 958, 505, 1035, 528),
        line("示例消息", 210, 567, 308, 601),
        line("手作茶铺 19:11", 189, 692, 1046, 746),
        line("欢迎到店", 211, 758, 1041, 800),
    )

    @Test fun matchesTitleAliasNotAnotherRowsMessageSummary() {
        val result = visibleWechatRows(viewport, lines(), true, "青禾") as VisibleWechatRowsResult.Candidates
        assertEquals(1, result.rows.size)
        assertEquals("林星(青禾)", result.rows.single().title)
        assertEquals(ReviewRect(206, 504, 449, 548), result.rows.single().titleBounds)
        assertEquals(ReviewRect(0, 458, 1080, 646), result.rows.single().rowBounds)
        val summaryOnly = visibleWechatRows(viewport, lines(), true, "曾分享") as VisibleWechatRowsResult.Candidates
        assertTrue(summaryOnly.rows.isEmpty())
        val exactSummary = lines().map { if (it.text == "青禾曾分享一张图片") it.copy(text = "青禾") else it }
        val exactSummaryResult = visibleWechatRows(viewport, exactSummary, true, "青禾") as VisibleWechatRowsResult.Candidates
        assertEquals(1, exactSummaryResult.rows.size)
        assertEquals("林星(青禾)", exactSummaryResult.rows.single().title)
    }

    @Test fun handlesMergedTitleAndTimestampAndDeduplicatesOverlappingResults() {
        val input = lines() + line("手作茶铺 19:11", 189, 692, 1046, 746)
        val result = visibleWechatRows(viewport, input, true, "手作茶铺") as VisibleWechatRowsResult.Candidates
        assertEquals("手作茶铺", result.rows.single().title)
    }

    @Test fun duplicateVisibleMatchesAreAmbiguous() {
        val input = lines().map { if (it.text == "小林") it.copy(text = "另外一位(青禾)") else it }
        assertEquals(VisibleWechatRowsResult.Ambiguous, visibleWechatRows(viewport, input, true, "青禾"))
    }

    @Test fun partialOcrConflictingOverlapsOrMissingStructureFailClosed() {
        assertEquals(VisibleWechatRowsResult.Unavailable, visibleWechatRows(viewport, lines(), false, "青禾"))
        val conflict = lines() + line("林星(青木)", 206, 504, 449, 548)
        assertEquals(VisibleWechatRowsResult.Unavailable, visibleWechatRows(viewport, conflict, true, "青禾"))
        assertEquals(VisibleWechatRowsResult.Unavailable, visibleWechatRows(viewport, lines().take(3), true, "青禾"))
        assertEquals(VisibleWechatRowsResult.Unavailable,
            visibleWechatRows(viewport, lines().filterNot { it.text == "示例消息" }, true, "青禾"))
        assertEquals(VisibleWechatRowsResult.Unavailable,
            visibleWechatRows(viewport, lines() + line("剪裁文字", 100, 190, 300, 220), true, "青禾"))
    }

    @Test fun noFuzzyAliasOrInternalWhitespaceMatching() {
        val misread = visibleWechatRows(viewport, lines(), true, "青木") as VisibleWechatRowsResult.Candidates
        assertTrue(misread.rows.isEmpty())
        val partialName = visibleWechatRows(viewport, lines(), true, "青") as VisibleWechatRowsResult.Candidates
        assertTrue(partialName.rows.isEmpty())
        val withSpace = visibleWechatRows(viewport, lines().map { if (it.text == "小林") it.copy(text = "A B") else it }, true, "AB") as VisibleWechatRowsResult.Candidates
        assertTrue(withSpace.rows.isEmpty())
    }

    @Test fun sameRowCropMayResolveOneCharacterButNotConflictingOrUnrelatedCrop() {
        val row = VisibleWechatRow("林星(青木)", ReviewRect(206, 504, 449, 548), ReviewRect(0, 504, 1080, 692))
        val crop = row.titleBounds
        val correct = line("林星(青禾)", 206, 504, 449, 548)
        assertEquals("林星(青禾)", resolveVisibleWechatTitle(row, crop, listOf(correct)))
        assertEquals("林星(青木)", resolveVisibleWechatTitle(row, crop, listOf(correct.copy(text = row.title))))
        assertEquals(null, resolveVisibleWechatTitle(row, crop, listOf(correct, correct.copy(text = row.title))))
        assertEquals(null, resolveVisibleWechatTitle(row, crop, listOf(correct.copy(text = "林川(青禾)"))))
        assertEquals(null, resolveVisibleWechatTitle(row, crop, listOf(correct.copy(bounds = ReviewRect(200, 500, 460, 550)))))
    }

    @Test fun cropFailureDiagnosticsDoNotChangeFailClosedDecisions() {
        val row = VisibleWechatRow("林星(青木)", ReviewRect(206, 504, 449, 548), ReviewRect(0, 504, 1080, 692))
        val crop = row.titleBounds
        val valid = line("林星(青禾)", 206, 504, 449, 548)
        assertEquals(VisibleWechatCropFailure.CROP_OUTSIDE_TITLE,
            diagnoseVisibleWechatTitle(row, ReviewRect(197, 504, 449, 548), listOf(valid)).failure)
        assertEquals(VisibleWechatCropFailure.EMPTY, diagnoseVisibleWechatTitle(row, crop, emptyList()).failure)
        assertEquals(VisibleWechatCropFailure.OUTSIDE_BOUNDS,
            diagnoseVisibleWechatTitle(row, crop, listOf(valid.copy(bounds = ReviewRect(205, 504, 449, 548)))).failure)
        assertEquals(VisibleWechatCropFailure.MULTIPLE_VALUES,
            diagnoseVisibleWechatTitle(row, crop, listOf(valid, valid.copy(text = row.title))).failure)
        assertEquals(VisibleWechatCropFailure.TOO_SHORT,
            diagnoseVisibleWechatTitle(row.copy(title = "林"), crop, listOf(valid.copy(text = "木"))).failure)
        assertEquals(VisibleWechatCropFailure.LENGTH_MISMATCH,
            diagnoseVisibleWechatTitle(row, crop, listOf(valid.copy(text = "林星(青"))).failure)
        assertEquals(VisibleWechatCropFailure.MULTIPLE_CHARACTER_DIFF,
            diagnoseVisibleWechatTitle(row, crop, listOf(valid.copy(text = "林日(黄禾)"))).failure)
        assertEquals(VisibleWechatCropFailure.BRACKET_MISMATCH,
            diagnoseVisibleWechatTitle(row, crop, listOf(valid.copy(text = "林星[青木)"))).failure)
        assertEquals(null, diagnoseVisibleWechatTitle(row, crop, listOf(valid)).failure)
    }

    @Test fun sameFrameCropVariantsMustAgreeWhenBothPass() {
        val row = VisibleWechatRow("林星(青木)", ReviewRect(206, 504, 449, 548), ReviewRect(0, 458, 1080, 646))
        val tight = row.titleBounds
        val padded = ReviewRect(198, 496, 457, 556)
        val corrected = line("林星(青禾)", 206, 504, 449, 548)
        val original = corrected.copy(text = row.title)
        fun variant(bounds: ReviewRect, vararg values: VisibleWechatLine) = VisibleWechatTitleCrop(bounds, values.toList())

        assertEquals("林星(青禾)", diagnoseVisibleWechatTitleVariants(row, listOf(variant(tight, corrected), variant(padded, corrected))).title)
        assertEquals("林星(青禾)", diagnoseVisibleWechatTitleVariants(row, listOf(variant(tight), variant(padded, corrected))).title)
        assertEquals("林星(青禾)", diagnoseVisibleWechatTitleVariants(row, listOf(variant(tight, corrected), variant(padded, corrected.copy(text = "林星(青")))).title)
        val conflicting = diagnoseVisibleWechatTitleVariants(row, listOf(variant(tight, corrected), variant(padded, original)))
        assertEquals(null, conflicting.title)
        assertEquals(VisibleWechatCropFailure.VARIANT_CONFLICT, conflicting.failure)
        val neither = diagnoseVisibleWechatTitleVariants(row, listOf(variant(tight), variant(padded, corrected.copy(text = "林星(青"))))
        assertEquals(VisibleWechatCropFailure.LENGTH_MISMATCH, neither.failure)
    }

    @Test fun titlePaddingStaysInRowAndNeverCoversOtherObservedText() {
        val input = lines()
        val row = (visibleWechatRows(viewport, input, true, "青禾") as VisibleWechatRowsResult.Candidates).rows.single()
        val crop = paddedVisibleWechatTitleCrop(viewport, row, input)
        assertEquals(ReviewRect(198, 496, 457, 556), crop)
        assertTrue(row.rowBounds.contains(crop!!))
        assertNull(paddedVisibleWechatTitleCrop(viewport, row, input + line("摘要", 205, 552, 420, 567)))
        assertNull(paddedVisibleWechatTitleCrop(viewport, row, input + line("20:09", 450, 504, 500, 528)))
        assertNull(paddedVisibleWechatTitleCrop(viewport, row, input + line("邻行", 200, 495, 400, 503)))
        assertNull(paddedVisibleWechatTitleCrop(viewport, row.copy(rowBounds = ReviewRect(0, 510, 1080, 646)), input))
        val merged = (visibleWechatRows(viewport, input, true, "手作茶铺") as VisibleWechatRowsResult.Candidates).rows.single()
        assertNull(paddedVisibleWechatTitleCrop(viewport, merged, input))
    }

    @Test fun listViewportRequiresCenteredHeaderAndOrderedBottomNavigation() {
        val navigation = listOf(
            line("微信(1)", 465, 44, 611, 94), line("微信(1)", 465, 177, 606, 226),
            line("微信", 104, 2349, 165, 2379), line("通讯录", 357, 2348, 450, 2379),
            line("发现", 644, 2347, 701, 2379), line("我", 931, 2349, 959, 2379),
        )
        assertEquals(ReviewRect(0, 226, 1080, 2347), visibleWechatListViewport(1080, 2400, navigation))
        assertNull(visibleWechatListViewport(1080, 2400, navigation.filterNot { it.text == "发现" }))
        assertNull(visibleWechatListViewport(1080, 2400, navigation.map { if (it.text == "通讯录") it.copy(bounds = ReviewRect(800, 2348, 900, 2379)) else it }))
        assertNull(visibleWechatListViewport(1080, 2400, navigation.map { if (it.text == "微信(1)") it.copy(bounds = ReviewRect(10, 44, 100, 94)) else it }))
        assertNull(visibleWechatListViewport(Int.MAX_VALUE, 2400, navigation))
    }
}
