package com.alipay.pi.service.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeExtractionTest {
    @Test fun emptyRootWithNoRenderedNodesIsUnavailable() {
        assertTrue(isEmptyRootWithoutNodes(rootBoundsEmpty = true, renderedNodes = ""))
        assertTrue(isEmptyRootWithoutNodes(rootBoundsEmpty = true, renderedNodes = " \n"))
    }

    @Test fun validEmptyRootAndRenderableDescendantsAreNotMisclassified() {
        assertFalse(isEmptyRootWithoutNodes(rootBoundsEmpty = false, renderedNodes = ""))
        assertFalse(isEmptyRootWithoutNodes(rootBoundsEmpty = true, renderedNodes = "[TextView] text=\"visible\"\n"))
        assertFalse(isEmptyRootWithoutNodes(rootBoundsEmpty = true, renderedNodes = "... [UI tree truncated]\n"))
    }
}
