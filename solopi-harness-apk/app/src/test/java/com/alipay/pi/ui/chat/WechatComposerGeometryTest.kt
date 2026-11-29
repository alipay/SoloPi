package com.alipay.pi.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WechatComposerGeometryTest {
    private val app = ReviewRect(0, 0, 1080, 2400)
    private val keyboard = ReviewRect(0, 1622, 1080, 2400)

    @Test fun relocatesEditorWhenKeyboardOpensAndTheSendButtonAppears() {
        val before = ReviewRect(130, 2271, 841, 2377)
        val focused = ReviewRect(130, 1512, 841, 1599)
        val composed = ReviewRect(130, 1491, 781, 1599)
        for ((surface, ime) in listOf(before to emptyList(), focused to listOf(keyboard), composed to listOf(keyboard))) {
            val rect = wechatEditorSurface(app, ime) { x, y ->
                when {
                    surface.contains(ReviewRect(x, y, x + 1, y + 1)) && x in 162..720 && y in 1538..1570 &&
                        x % 12 < 8 -> 0x242424
                    surface.contains(ReviewRect(x, y, x + 1, y + 1)) -> 0xffffff
                    ime.isNotEmpty() && y >= keyboard.top -> 0
                    else -> 0xf7f7f7
                }
            }
            assertNotNull(rect)
            assertTrue(rect!!.contains(ReviewRect(160, surface.top + 4, surface.right - 8, surface.bottom - 4)))
            assertEquals(surface.bottom, rect.bottom)
            if (ime.isNotEmpty()) assertTrue(rect.bottom <= keyboard.top)
        }
    }

    @Test fun refusesIndistinctOrFloatingEditorGeometry() {
        assertNull(wechatEditorSurface(app, emptyList()) { _, _ -> 0xf7f7f7 })
        assertNull(wechatEditorSurface(app, listOf(keyboard.copy(left = 100))) { _, _ -> 0xffffff })
    }

    @Test fun detectsTheKeyboardHiddenComposerAboveTheNavigationInset() {
        val surface = ReviewRect(130, 2208, 842, 2314)
        fun editor(ime: List<ReviewRect>, offset: Int) = wechatEditorSurface(app, ime) { x, y ->
            if (x in surface.left until surface.right && y + offset in surface.top until surface.bottom) 0xffffff
            else 0xf7f7f7
        }

        val detected = editor(emptyList(), offset = 0)
        assertNotNull(detected)
        assertEquals(surface.bottom, detected!!.bottom)
        assertNull(editor(emptyList(), offset = 80))
        assertNull(editor(listOf(keyboard), offset = app.bottom - keyboard.top))
    }

    @Test fun locatesAnExpandedMultilineDraft() {
        val surface = ReviewRect(132, 1120, 782, 1595)
        val editor = wechatEditorSurface(app, listOf(keyboard)) { x, y ->
            when {
                x in surface.left until surface.right && y in surface.top until surface.bottom -> 0xffffff
                y >= keyboard.top -> 0
                else -> 0xf7f7f7
            }
        }
        assertNotNull(editor)
        assertEquals(surface.top, editor!!.top)
        assertEquals(surface.bottom, editor.bottom)
        assertTrue(wechatRegionsPlausible(app, SecondaryReviewRegions(ReviewRect(160, 145, 920, 230), editor)))
    }

    @Test fun usesFullRecognizedTitleAndRejectsListRowsAndGroupCounts() {
        val title = WechatOcrLine("显示名（太玄）", ReviewRect(397, 45, 640, 91), "ocr")
        val resolved = wechatComposerTitle(listOf(title), app, "太玄")
        assertEquals(title.text, resolved?.first)
        assertTrue(resolved!!.second.contains(title.bounds))
        assertNull(wechatComposerTitle(listOf(title.copy(bounds = ReviewRect(206, 306, 447, 355))), app, "太玄"))
        val count = WechatOcrLine("(3)", ReviewRect(650, 45, 680, 91), "ocr")
        assertNull(wechatComposerTitle(listOf(title, count), app, "太玄"))
    }

    @Test fun autoReplyCanLocateARecentAndroidTitleBelowTheStatusBar() {
        val title = WechatOcrLine("太玄", ReviewRect(460, 177, 620, 220), "ocr")
        val sideBadge = WechatOcrLine("(3)", ReviewRect(40, 184, 88, 210), "ocr")
        val result = wechatComposerTitle(listOf(title, sideBadge), app, "测试联系人（太玄）", allowPartialNickname = true)
        assertEquals(title.text, result?.first)
        assertTrue(result!!.second.contains(title.bounds))
        assertNull(wechatComposerTitle(listOf(title, sideBadge), app, "测试联系人（太玄）"))
    }

    @Test fun isolatesGreenControlWithoutAdjacentIconOrKeyboard() {
        val strip = ReviewRect(783, 1470, 1080, keyboard.top)
        val button = ReviewRect(916, 1498, 1051, 1584)
        val icon = ReviewRect(810, 1503, 880, 1579)
        val crop = wechatGreenButtonCrop(app, strip) { x, y ->
            val pixel = ReviewRect(x, y, x + 1, y + 1)
            when {
                button.contains(pixel) && x in 945..1025 && (y in 1521..1530 || y in 1548..1563) -> 0xffffff
                button.contains(pixel) || y >= keyboard.top -> 0x07c160
                icon.contains(pixel) -> 0x222222
                else -> 0xf7f7f7
            }
        }
        assertEquals(ReviewRect(909, 1491, 1058, 1591), crop)
        assertNull(wechatGreenButtonCrop(app, strip) { x, y ->
            val pixel = ReviewRect(x, y, x + 1, y + 1)
            if (button.contains(pixel) || icon.contains(pixel)) 0x07c160 else 0xf7f7f7
        })
    }
}
