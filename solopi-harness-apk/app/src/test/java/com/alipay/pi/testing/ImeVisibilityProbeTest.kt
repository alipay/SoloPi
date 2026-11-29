package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImeVisibilityProbeTest {
    @Test fun readsOnlyUnambiguousInputShownState() {
        assertEquals(true, ImeVisibilityProbe.parse("mShowRequested=true mInputShown=true\n"))
        assertEquals(false, ImeVisibilityProbe.parse("mInputShown=false\nmInputShown=false"))
        assertNull(ImeVisibilityProbe.parse("mInputShown=true\nmInputShown=false"))
        assertNull(ImeVisibilityProbe.parse("mIsInputViewShown=true"))
        assertNull(ImeVisibilityProbe.parse("mInputShown=maybe"))
        assertNull(ImeVisibilityProbe.parse("x".repeat(256 * 1024 + 1)))
    }
}
