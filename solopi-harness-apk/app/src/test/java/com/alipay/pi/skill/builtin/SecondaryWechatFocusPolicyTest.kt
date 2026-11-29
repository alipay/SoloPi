package com.alipay.pi.skill.builtin

import com.alipay.pi.ui.chat.ReviewRect
import com.alipay.pi.ui.chat.SecondaryReviewRegions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryWechatFocusPolicyTest {
    @Test fun keyboardCoordinatesFromPixelFailureCanBeCorrectedWithoutAllowingInputInsideIme() {
        val app = ReviewRect(0, 0, 1080, 2400)
        val keyboard = ReviewRect(0, 1622, 1080, 2400)
        val regions = SecondaryReviewRegions(ReviewRect(380, 30, 660, 100), ReviewRect(130, 1640, 890, 1790))
        val wrongPoint = ReviewRect(200, 1715, 201, 1716)
        assertNull(visibleWechatDraftRegions(app, regions, listOf(keyboard), wrongPoint))
        assertEquals(1622, wechatKeyboardTopForCorrection(app, regions.draft, listOf(keyboard), wrongPoint))
        assertEquals(1622, wechatKeyboardTopForCorrection(app.copy(bottom = 1622), regions.draft, listOf(keyboard), wrongPoint))
        val corrected = regions.copy(draft = ReviewRect(130, 1520, 890, 1610))
        val correctPoint = ReviewRect(200, 1560, 201, 1561)
        assertEquals(corrected, visibleWechatDraftRegions(app, corrected, listOf(keyboard), correctPoint))
        assertNull(wechatKeyboardTopForCorrection(app, corrected.draft, listOf(keyboard), correctPoint))
        assertNull(wechatKeyboardTopForCorrection(app, regions.draft, listOf(keyboard, keyboard), wrongPoint))
        assertNull(wechatKeyboardTopForCorrection(app, regions.draft, listOf(keyboard.copy(left = 100)), wrongPoint))
    }

    @Test fun smallBottomKeyboardOverlapIsClippedButUnsafeCasesAreRejected() {
        val app = ReviewRect(0, 0, 1080, 2400)
        val regions = SecondaryReviewRegions(ReviewRect(100, 0, 800, 100), ReviewRect(120, 1510, 780, 1635))
        val ime = ReviewRect(0, 1622, 1080, 2400)
        val point = ReviewRect(145, 1565, 146, 1566)
        assertEquals(regions.copy(draft = ReviewRect(120, 1510, 780, 1622)),
            visibleWechatDraftRegions(app, regions, listOf(ime), point))
        assertEquals(regions, visibleWechatDraftRegions(app, regions, emptyList(), point))
        assertNull(visibleWechatDraftRegions(app, regions, listOf(ime.copy(top = 1550)), point))
        assertNull(visibleWechatDraftRegions(app, regions, listOf(ime.copy(left = 200)), point))
        assertNull(visibleWechatDraftRegions(app, regions, listOf(ime.copy(bottom = 1630)), point))
        assertNull(visibleWechatDraftRegions(app, regions, listOf(ime), ReviewRect(145, 1623, 146, 1624)))
        assertNull(visibleWechatDraftRegions(app, regions, listOf(ime, ime), point))
        val tiny = regions.copy(draft = ReviewRect(120, 1600, 780, 1630))
        assertNull(visibleWechatDraftRegions(app, tiny, listOf(ime), ReviewRect(145, 1610, 146, 1611)))
    }

    @Test fun alreadyFocusedEmptyFieldRequiresSameSessionAndExplicitCursorConfirmation() {
        assertTrue(mayUseAlreadyFocusedInput(4, 4, true, true, true, true, true))
        assertFalse(mayUseAlreadyFocusedInput(4, 5, true, true, true, true, true))
        assertFalse(mayUseAlreadyFocusedInput(4, 4, false, true, true, true, true))
        assertFalse(mayUseAlreadyFocusedInput(4, 4, true, false, true, true, true))
        assertFalse(mayUseAlreadyFocusedInput(4, 4, true, true, false, true, true))
        assertFalse(mayUseAlreadyFocusedInput(4, 4, true, true, true, false, true))
        assertFalse(mayUseAlreadyFocusedInput(4, 4, true, true, true, true, false))
    }

    @Test fun epochChangeDuringReviewNeverUsesPriorEditor() {
        assertFalse(mayUseAlreadyFocusedInput(10, 11, true, true, true, true, true))
        assertFalse(mayUseAlreadyFocusedInput(10, 9, true, true, true, true, true))
    }
}
