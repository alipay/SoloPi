package com.alipay.pi.ui.chat

import java.security.MessageDigest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class SecondaryReviewWindowPolicyTest {
    @Test fun visualHashKeepsPixelByteOrderAcrossRows() {
        val rows = arrayOf(intArrayOf(0x01020304, 0x05060708), intArrayOf(0x090a0b0c, 0x0d0e0f10))
        val expected = MessageDigest.getInstance("SHA-256").digest(ByteArray(16) { (it + 1).toByte() })
        val actual = hashReviewedPixels(listOf(ReviewRect(0, 0, 2, 2))) { _, index, output ->
            rows[index].copyInto(output)
        }
        assertTrue(actual.contentEquals(expected))
    }

    @Test fun stablePixelsIgnoreOnlyTheIndependentlyConfirmedDraft() {
        val app = ReviewRect(0, 0, 8, 8)
        val draft = ReviewRect(2, 4, 6, 6)
        val regions = requireNotNull(reviewRegionsOutsideDraft(app, draft))
        fun hash(pixels: IntArray) = hashReviewedPixels(regions) { rect, row, output ->
            pixels.copyInto(output, 0, row * 8 + rect.left, row * 8 + rect.right)
        }
        val baseline = IntArray(64) { it }
        assertTrue(hash(baseline).contentEquals(hash(baseline.copyOf())))
        val blink = baseline.copyOf().apply { this[5 * 8 + 3] = -1 }
        assertTrue("A cursor blink within the confirmed draft is allowed", hash(baseline).contentEquals(hash(blink)))
        val titleChange = baseline.copyOf().apply { this[1 * 8 + 3] = -1 }
        assertFalse("A changed title must fail", hash(baseline).contentEquals(hash(titleChange)))
        val otherInput = baseline.copyOf().apply { this[5 * 8 + 6] = -1 }
        assertFalse("Changes just outside the confirmed draft must fail", hash(baseline).contentEquals(hash(otherInput)))
        assertNull(reviewRegionsOutsideDraft(app, app))
        assertNull(reviewRegionsOutsideDraft(app, ReviewRect(0, 0, 9, 8)))
    }
    private val app = ReviewRect(0, 0, 1080, 2400)
    private val regions = SecondaryReviewRegions(ReviewRect(100, 50, 900, 150), ReviewRect(100, 1400, 900, 1490))
    private val ime = ReviewRect(0, 1500, 1080, 2400)

    @Test fun permitsOneImeOutsideBothReviewRegions() {
        assertTrue(reviewRegionsAllowed(app, regions, listOf(ime), emptyList(), false))
        assertTrue(reviewRegionsAllowed(app, regions, emptyList(), emptyList(), false))
    }

    @Test fun requiresValidDistinctRegionsWithinApp() {
        assertFalse(reviewRegionsAllowed(app, null, emptyList(), emptyList(), false))
        assertFalse(reviewRegionsAllowed(app, regions.copy(title = ReviewRect(0, 0, 0, 1)), emptyList(), emptyList(), false))
        assertFalse(reviewRegionsAllowed(app, regions.copy(draft = ReviewRect(1000, 1000, 1100, 1200)), emptyList(), emptyList(), false))
        assertFalse(reviewRegionsAllowed(app, regions.copy(draft = regions.title), emptyList(), emptyList(), false))
    }

    @Test fun rejectsCoveredRegionsAndAmbiguousOrProtectedWindows() {
        assertFalse(reviewRegionsAllowed(app, regions, listOf(ReviewRect(0, 1400, 1080, 2400)), emptyList(), false))
        assertFalse(reviewRegionsAllowed(app, regions, listOf(ime, ime), emptyList(), false))
        assertFalse(reviewRegionsAllowed(app, regions, emptyList(), listOf(ReviewRect(5, 5, 20, 20)), false))
        assertFalse(reviewRegionsAllowed(app, regions, emptyList(), emptyList(), true))
        assertFalse(reviewRegionsAllowed(app, regions, listOf(ReviewRect(0, 0, 0, 0)), emptyList(), false))
    }

    @Test fun ignoresOtherWindowsOnlyWhenCompletelyOutsideApp() {
        assertTrue(reviewRegionsAllowed(app, regions, emptyList(), listOf(ReviewRect(1080, 0, 1100, 10)), false))
    }
}
