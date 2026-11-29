package com.alipay.pi.service.display

import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewFrameGeometryTest {
    @Test fun scalesWithoutDistortingPortraitOrLandscape() {
        assertEquals(320 to 640, PreviewFrameGeometry(1080, 2160, 0).size(320))
        assertEquals(640 to 320, PreviewFrameGeometry(1080, 2160, 1).size(320))
        assertEquals(100 to 200, PreviewFrameGeometry(100, 200, 2).size(320))
        assertEquals(200 to 100, PreviewFrameGeometry(100, 200, 3).size(320))
    }
}
