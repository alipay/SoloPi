package com.alipay.pi.skill.builtin

import com.alipay.pi.service.display.SecondaryCropRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrRegionTest {
    @Test fun mapsScaledBoundsBackToOriginalPixelsIncludingOddEdges() {
        val region = SecondaryCropRect(101, 205, 501, 305)
        assertEquals(SecondaryCropRect(102, 207, 106, 210),
            mapOcrRegionBounds(SecondaryCropRect(3, 5, 9, 9), region))
        assertEquals(region, mapOcrRegionBounds(SecondaryCropRect(0, 0, 800, 200), region))
        assertNull(mapOcrRegionBounds(SecondaryCropRect(0, 0, 801, 200), region))
        assertNull(mapOcrRegionBounds(SecondaryCropRect(0, 0, 0, 20), region))
    }

    @Test fun rejectsOutOfScreenEmptyAndOversizedRegions() {
        assertTrue(isValidOcrRegion(SecondaryCropRect(10, 20, 1000, 80), 1080, 2400))
        assertFalse(isValidOcrRegion(SecondaryCropRect(-1, 20, 50, 80), 1080, 2400))
        assertFalse(isValidOcrRegion(SecondaryCropRect(10, 20, 1081, 80), 1080, 2400))
        assertFalse(isValidOcrRegion(SecondaryCropRect(10, 20, 10, 80), 1080, 2400))
        assertFalse(isValidOcrRegion(SecondaryCropRect(0, 0, 2001, 2000), 3000, 3000))
        assertTrue(isValidOcrRegion(SecondaryCropRect(0, 0, 2000, 2000), 3000, 3000))
    }
}
